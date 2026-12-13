(ns metrics.abstraction
  "Abstraction opportunities: code shapes that recur often enough that pulling
  them out as a function would make the project smaller.  Where near-duplicates
  say two definitions are alike, this says what they share, with holes for
  where they differ, and how much extracting it would save.

  The method follows babble (Cao, Kunkel, Nandi, Willsey, Tatlock and
  Polikarpova, babble: Learning better abstractions with e-graphs and
  anti-unification, POPL 2023):

    1. Every definition goes into one e-graph (metrics.egraph), so shared
       subterms are one class, and the e-graph is saturated with rewrites
       that only undo syntactic sugar: the threading macros, when, when-not,
       if-not and an explicit nil else.  An e-class then holds a form as
       written and as expanded, and two definitions that differ only in how
       they were sugared meet.

    2. Pairs of e-classes are anti-unified.  First-order anti-unification
       (Plotkin, A note on inductive generalization, 1970) finds the least
       general pattern two terms share; over an e-graph each pair of
       same-operator e-nodes is tried, so the pattern can be found through
       any of the forms the rewrites made equal.  As in Plotkin, the same
       pair of subterms is always the same variable.  Results are memoized
       per pair of classes and cut to a beam of the most specific.

       A local is never left concrete: its name means nothing outside the
       definition that binds it.  Locals become variables, and a variable in
       a binding position is a binder of the extracted function, not one of
       its parameters.

    3. Each pattern is matched back over the e-graph to count its uses, and
       scored as Stitch does (Bowers, Olausson, Wong, Grand, Tenenbaum, Ellis
       and Solar-Lezama, Top-down synthesis for library learning, POPL 2023):
       each use saves the pattern less a call, and the definition costs the
       pattern, its parameters and a little overhead.  What a pattern weighs
       is counted in bits, after Allamanis and Sutton (Mining idioms from
       source code, FSE 2014) and Allamanis, Barr, Bird, Devanbu, Marron and
       Sutton (Mining semantic loop idioms, TSE 2018): a node counts by how
       unlikely the code's own grammar makes it where it stands, so syntax
       the grammar all but dictates, and shapes the code is full of, are
       worth little next to the ones that say something.

  Comparing every pair of classes is quadratic, so pairs are only made inside
  a bucket of classes with the same operator and head, sorted by a sketch of
  their shape, each paired with its next few neighbours: the sorted
  neighbourhood method of record linkage (Hernandez and Stolfo, The
  merge/purge problem for large databases, 1995).  Copies sort together, so
  a pattern used often is very likely to have some pair of its uses compared."
  (:require [clojure.edn :as edn]
            [clojure.set :as set]
            [metrics.egraph :as eg]
            [metrics.tokens :as tokens]))

(def defaults
  "min-size: the fewest nodes a pattern needs to be worth naming.  max-arity:
  the most parameters it may take.  window: how many sorted neighbours each
  class is paired with.  beam: patterns kept per pair of classes.  depth: how
  deep anti-unification goes.  max-iters: saturation rounds."
  {:min-size 8 :max-arity 4 :window 8 :beam 3 :depth 12 :max-iters 6 :top 25})

;; --- forms as terms ----------------------------------------------------------

(defn- sym-name [s]
  (if (= "clojure.core" (namespace s)) (name s) (str s)))

(defn- comment-form? [x]
  (and (seq? x) (symbol? (first x)) (= "comment" (sym-name (first x)))))

(defn- elements
  "A collection's kind and the elements a term holds, in a fixed order: fn* as
  fn, comment forms dropped, map entries and set members sorted."
  [x]
  (cond
    (seq? x) [:list (remove comment-form? (if (= 'fn* (first x)) (cons 'fn (rest x)) x))]
    (vector? x) [:vec x]
    (map? x) [:map (mapcat identity (sort-by (comp pr-str key) x))]
    :else [:set (sort-by pr-str x)]))

(defn- atom-term [locals x]
  (cond
    (symbol? x) (if (contains? locals x) [[:local (str x)]] [[:sym (sym-name x)]])
    (string? x) [[:str x]]
    (or (keyword? x) (number? x) (boolean? x) (nil? x) (char? x)) [[:lit (pr-str x)]]
    :else [[:re (str x)]]))

(defn encode
  "A form as a term for the e-graph; the symbols in locals as locals.  Strings
  and regexes keep their text: unlike compression, which blanks them, an
  abstraction has to take a differing string as a parameter.  fn* reads as fn; map
  entries and set members are sorted, so their order does not matter."
  [locals x]
  (if (coll? x)
    (let [[kind xs] (elements x)]
      (into [[kind (count xs)]] (map #(encode locals %)) xs))
    (atom-term locals x)))

;; --- the sugar rules ---------------------------------------------------------

(defn- syms
  "The symbol names id's class holds."
  [g id]
  (into #{} (keep (fn [n] (when (= :sym (ffirst n)) (second (first n))))) (eg/nodes g id)))

(defn- list-nodes [g id]
  (sort-by pr-str (filter #(= :list (ffirst %)) (eg/nodes g id))))

(defn- nil-class? [g id]
  (contains? (eg/nodes g id) [[:lit "nil"]]))

(defn- cls [id] [:class id])

(defn- call [head & args]
  (into [[:list (inc (count args))] [[:sym head]]] args))

(defn- step
  "acc threaded into one step of -> (or ->> when last?)."
  [g s acc last?]
  (if-let [n (first (list-nodes g s))]
    (let [[f & args] (map cls (subvec n 1))
          xs (if last? (concat [f] args [acc]) (concat [f acc] args))]
      (into [[:list (count xs)]] xs))
    [[:list 2] (cls s) acc]))

(defn- thread [g [x & steps] last?]
  (reduce (fn [acc s] (step g s acc last?)) (cls x) steps))

(defn- one-armed-if [c body]
  (call "if" c (if (next body) (apply call "do" body) (first body))))

(def ^:private sugar
  "By head: the term a call equals with that sugar undone, or nil when the rule
  does not apply.  Each takes the graph and the call's argument classes, at least
  two of them."
  {"->" (fn [g kids] (thread g kids false))
   "->>" (fn [g kids] (thread g kids true))
   "when" (fn [_ [c & body]] (one-armed-if (cls c) (map cls body)))
   "when-not" (fn [_ [c & body]] (apply call "when" (call "not" (cls c)) (map cls body)))
   "if-not" (fn [_ [c & body]]
              (when (<= (count body) 2) (apply call "if" (call "not" (cls c)) (map cls body))))
   "if" (fn [g [c a e :as kids]]
          (when (and (= 3 (count kids)) (nil-class? g e)) (call "if" (cls c) (cls a))))})

(defn- rewrites
  "The terms an e-node equals by undoing one piece of sugar."
  [g node]
  (let [[op h & kids] node]
    (when (and (= :list (first op)) h (>= (count kids) 2))
      (keep (fn [head] (when-let [rule (sugar head)] (rule g kids))) (syms g h)))))

(defn saturate
  "g with the sugar rules applied until nothing new comes of them, or for
  max-iters rounds."
  [g opts]
  (let [max-iters (:max-iters opts (:max-iters defaults))]
    (loop [g g i 0]
      (let [work (for [id (eg/class-ids g) n (eg/nodes g id) t (rewrites g n)] [id t])
            g' (eg/rebuild (reduce (fn [g [id t]]
                                     (let [[g nid] (eg/add-derived g t)] (eg/union g id nid)))
                                   g work))]
        (if (or (>= (inc i) max-iters)
                (and (= (:next g) (:next g')) (= (count (:classes g)) (count (:classes g')))))
          g'
          (recur g' (inc i)))))))

;; --- anti-unification --------------------------------------------------------

(defn- term-size [t]
  (reduce + 1 (map term-size (rest t))))

(defn- class-size
  "The node count of the cheapest form of id's class."
  [{:keys [g ex sizes] :as ctx} id]
  (let [id (eg/find g id)]
    (or (get @sizes id)
        (let [n (reduce + 1 (map #(class-size ctx %) (subvec (second (get ex id)) 1)))]
          (swap! sizes assoc id n)
          n))))

(def ^:private derived-weight
  "What a pattern node counts for when it was matched through a rewrite on
  either side rather than as written.  An expansion is a node or two larger than
  its sugar, so counted at all it would win as the more specific pattern, and the
  report would show code nobody wrote.  At nothing, an expansion and its sugar
  tie and the sugar, found first, is kept; the saving stays a lower bound."
  0)

(defn- pattern-size
  "A pattern's concrete nodes: variables are free, and a node only a rewrite
  made counts derived-weight.  A node built by anti-unification carries its
  size; one renumbered or built otherwise is counted."
  [ctx p]
  (case (first p)
    (:hole :var) 0
    :class (class-size ctx (second p))
    (or (::size (meta p))
        (reduce + (if (::derived (meta p)) derived-weight 1) (map #(pattern-size ctx %) (rest p))))))

(defn- holes
  "A pattern's distinct variables, carried like its size."
  [p]
  (case (first p)
    (:hole :var) #{p}
    :class #{}
    (or (::holes (meta p)) (into #{} (mapcat holes) (rest p)))))

(defn- node-pattern
  "A pattern node of op with no children yet, its size and variables to be
  kept up as they are added."
  [op derived?]
  (with-meta [op] {::derived derived? ::size (if derived? derived-weight 1) ::holes #{}}))

(defn- add-child
  "A pattern node with one more child pattern."
  [ctx node p]
  (let [m (meta node)]
    (with-meta (conj node p)
      (assoc m
             ::size (+ (::size m) (pattern-size ctx p))
             ::holes (into (::holes m) (holes p))))))

(defn- best
  "The beam most specific patterns: most concrete nodes, then fewest variables.
  Stable, so of equals the first found stays."
  [ctx ps]
  (->> (distinct ps)
       (map (fn [p] [[(- (pattern-size ctx p)) (count (holes p))] p]))
       (sort-by first)
       (take (:beam ctx))
       (mapv second)))

(declare au)

(defn- ordered-nodes
  "id's nodes, those from the source first, then by hash for a fixed order."
  [g id]
  (sort-by (fn [n] [(if (eg/source-node? g id n) 0 1) (hash n)]) (eg/nodes g id)))

(defn- au-pair
  "The patterns two e-nodes with the same operator share: the operator over each
  pair of children's patterns, cut to the beam as each child is added.  A node
  either side got from a rewrite is marked derived."
  [{:keys [g] :as ctx} depth [a na] [b nb]]
  (let [derived? (not (and (eg/source-node? g a na) (eg/source-node? g b nb)))]
    (reduce (fn [combos [ka kb]]
              (let [ps (au ctx (dec depth) ka kb)]
                (best ctx (for [c combos p ps] (add-child ctx c p)))))
            [(node-pattern (first na) derived?)]
            (map vector (subvec na 1) (subvec nb 1)))))

(defn- au-nodes
  "The patterns two classes share through a pair of their e-nodes with the same
  operator.  Source nodes come first, so of two equal patterns the one as
  written is kept."
  [{:keys [g] :as ctx} depth a b]
  (best ctx
        (for [na (ordered-nodes g a)
              nb (ordered-nodes g b)
              :when (and (= (first na) (first nb)) (not= :local (ffirst na)))
              p (au-pair ctx depth [a na] [b nb])]
          p)))

(defn- au
  "The patterns classes a and b share, the variable [:hole a b] always among
  them.  A class with no locals that is shared outright stays concrete.  The
  memo is keyed by depth too: a pair met with little depth left is cut short,
  and that must not stand for the pair met with more."
  [{:keys [g memo] :as ctx} depth a b]
  (let [a (eg/find g a) b (eg/find g b)]
    (if (and (= a b) (not (eg/local? g a)))
      [(cls a)]
      (or (get @memo [a b depth])
          (let [r (if (pos? depth)
                    (best ctx (conj (au-nodes ctx depth a b) [:hole a b]))
                    [[:hole a b]])]
            (swap! memo assoc [a b depth] r)
            r)))))

(defn- context [g opts]
  {:g g :ex (eg/extraction g) :sizes (atom {}) :memo (atom {}) :bits (atom {})
   :beam (:beam opts (:beam defaults))
   :depth (:depth opts (:depth defaults))})

(defn- anti-unify*
  "The patterns classes a and b share, rooted in a node: never a bare variable,
  and never a class kept whole."
  [ctx a b]
  (au-nodes ctx (:depth ctx) (eg/find (:g ctx) a) (eg/find (:g ctx) b)))

(defn anti-unify
  "The most specific patterns classes a and b share, rooted in a node."
  [g a b opts]
  (anti-unify* (context g opts) a b))

;; --- information -------------------------------------------------------------

(defn- label-of
  "A term node's label as the grammar counts it: every local is one label, its
  name meaning nothing outside the definition that binds it."
  [l]
  (if (= :local (first l)) [:local] l))

(defn- log2 [x]
  (/ (Math/log (double x)) (Math/log 2.0)))

(defn- tally [m k]
  (assoc! m k (inc (get m k 0))))

(defn- count-term
  "The counts with term t and everything under it added: each node by its kind
  and by its label, and each child by its parent's kind, its slot and its
  label.  The counts are transients, [nodes labels places filled]."
  [[nodes labels places filled] t]
  (let [l (label-of (first t))
        k (first l)
        acc [(tally nodes k) (tally labels l) places filled]]
    (reduce-kv (fn [[nodes labels places filled] i kid]
                 (count-term [nodes labels (tally places [k i])
                              (tally filled [k i (label-of (first kid))])]
                             kid))
               acc (vec (rest t)))))

(defn grammar
  "The code's own grammar, as Allamanis and Sutton's idiom mining starts from,
  fitted to terms: how many bits a label carries as child i of a node of kind
  k, {:child {[k i label] bits}}; how many it carries given only its kind,
  {:own {label bits}}; how many nodes of each kind there are, {:nodes {kind
  n}}; and the bits a child carries on average, :per-node.  A label the
  grammar all but dictates where it stands, as the vector after a let, carries
  next to nothing."
  [terms]
  (let [[nodes labels places filled]
        (map persistent! (reduce count-term (repeatedly 4 #(transient {})) terms))
        bits (fn [[[k i] n]] (log2 (/ (double (places [k i])) n)))
        child (into {} (map (fn [[key :as e]] [key (bits e)])) filled)
        weight (reduce + 0 (vals filled))]
    {:child child
     :own (into {} (map (fn [[l n]] [l (log2 (/ (double (nodes (first l))) n))])) labels)
     :nodes nodes
     :per-node (if (pos? weight)
                 (/ (reduce + 0.0 (map (fn [[key n]] (* n (child key))) filled)) weight)
                 0.0)}))

(defn- bits-at
  "The bits of label l as child i of a node of kind k."
  [gr k i l]
  (get (:child gr) [k i (label-of l)] 0.0))

(defn- best-node [{:keys [g ex]} id]
  (second (get ex (eg/find g id))))

(declare inner-bits)

(defn- class-bits
  "The bits of class id's cheapest form standing as child i of a node of kind
  k: its own label there, unless only a rewrite made it, and all under it."
  [{:keys [g gr] :as ctx} k i id]
  (let [id (eg/find g id)
        n (best-node ctx id)]
    (+ (if (eg/source-node? g id n) (bits-at gr k i (first n)) 0.0)
       (inner-bits ctx id))))

(defn- inner-bits
  "The bits of everything under the root of class id's cheapest form."
  [{:keys [g bits] :as ctx} id]
  (let [id (eg/find g id)]
    (or (get @bits id)
        (let [n (best-node ctx id)
              b (reduce + 0.0 (map-indexed #(class-bits ctx (ffirst n) %1 %2) (subvec n 1)))]
          (swap! bits assoc id b)
          b))))

(declare below-bits)

(defn- pattern-bits-at
  "The bits of pattern p as child i of a node of kind k: variables are free, a
  class kept whole counts all of its cheapest form, and a node only a rewrite
  made counts nothing for itself, as it counts nothing for the pattern's size."
  [ctx k i p]
  (case (first p)
    (:hole :var) 0.0
    :class (class-bits ctx k i (second p))
    (+ (if (::derived (meta p)) 0.0 (bits-at (:gr ctx) k i (first p)))
       (below-bits ctx p))))

(defn- below-bits [ctx p]
  (reduce + 0.0 (map-indexed #(pattern-bits-at ctx (ffirst p) %1 %2) (rest p))))

(defn- pattern-bits
  "The bits of a pattern's concrete nodes: its root by its label's kind alone,
  the rest where they stand."
  [ctx p]
  (+ (if (::derived (meta p)) 0.0 (get (:own (:gr ctx)) (label-of (first p)) 0.0))
     (below-bits ctx p)))

;; --- patterns as forms -------------------------------------------------------

(defn- number-holes
  "A pattern with its holes numbered [:var i] by first appearance."
  [p]
  (let [seen (atom {})
        walk (fn walk [p]
               (case (first p)
                 :hole (or (get @seen p)
                           (let [v [:var (count @seen)]] (swap! seen assoc p v) v))
                 :class p
                 (with-meta (into [(first p)] (map walk) (rest p)) (meta p))))]
    (walk p)))

(defn- var-symbol [i]
  (symbol (str "?" (if (< i 26) (char (+ 97 i)) (str "v" i)))))

(defn- edn-symbol
  "The symbol named s, or, when its name is not edn that prints back as itself,
  the call that makes it.  The Scheme reader keeps characters and numbers as
  symbols: 0 reads fine, but #\\L and #x1F are no edn."
  [s]
  (if (= s (try (pr-str (edn/read-string s)) (catch Throwable _ nil)))
    (symbol s)
    (list 'symbol s)))

(defn- form-of
  "The Clojure form of a term or pattern node, its children already forms."
  [[kind x] kids]
  (case kind
    :list (apply list kids)
    :vec (vec kids)
    :map (apply array-map kids)
    :set (set kids)
    (:sym :local) (edn-symbol x)
    :str x
    ;; edn has no regex literal: the call that makes one reads back
    :re (list 're-pattern x)
    :lit (edn/read-string x)))

(defn- term-form [t]
  (form-of (first t) (map term-form (rest t))))

(defn- pattern-form [{:keys [g ex]} p]
  (case (first p)
    :var (var-symbol (second p))
    :hole (symbol (str "?" (second p) "-" (nth p 2)))
    :class (term-form (eg/best-term g ex (second p)))
    (form-of (first p) (map #(pattern-form {:g g :ex ex} %) (rest p)))))

(defn render
  "A pattern as a Clojure form, its variables ?a, ?b and so on."
  ([g p] (render g (eg/extraction g) p))
  ([g ex p] (pattern-form {:g g :ex ex} (number-holes p))))

(defn- binders
  "The variables a pattern's form binds: they name a local of the extracted
  function rather than one of its parameters."
  [form]
  (set (mapcat tokens/introduced (filter seq? (tree-seq coll? seq form)))))

(defn- variable? [x]
  (and (symbol? x) (= \? (first (str x)))))

(defn- variables [form]
  (set (filter variable? (tree-seq coll? seq form))))

(def ^:private binding-heads
  '#{let let* loop loop* for doseq dotimes binding with-open with-redefs
     when-let if-let when-some if-some when-first letfn})

(defn- malformed?
  "Does the pattern put a variable where a binding vector or params vector goes?
  That is a macro's job, not a function's."
  [form]
  (some (fn [f]
          (let [h (first f)]
            (or (and (contains? binding-heads h) (variable? (second f)))
                (and (contains? '#{fn fn*} h)
                     (or (variable? (second f))
                         (and (symbol? (second f)) (variable? (nth f 2 nil))))))))
        (filter seq? (tree-seq coll? seq form))))

;; --- matching ----------------------------------------------------------------

(defn- match
  "The substitutions under which pattern p matches class c, extending s."
  [g p c s]
  (case (first p)
    :var (let [c (eg/find g c)]
           (if-let [b (get s (second p))]
             (when (= b c) [s])
             [(assoc s (second p) c)]))
    :class (when (= (eg/find g (second p)) (eg/find g c)) [s])
    (for [n (eg/nodes g c)
          :when (= (first n) (first p))
          s' (reduce (fn [ss [kp kc]] (mapcat #(match g kp kc %) ss))
                     [s]
                     (map vector (rest p) (subvec n 1)))]
      s')))

(defn- node-key
  "Where a node is indexed: its operator, and for a list its head's class."
  [g n]
  (if (= :list (ffirst n))
    [(first n) (some->> (second n) (eg/find g))]
    [(first n)]))

(defn- pattern-key [g p]
  (if (= :list (ffirst p))
    (when (= :class (first (second p))) [(first p) (eg/find g (second (second p)))])
    [(first p)]))

(defn- node-index [g ids]
  (reduce (fn [m id]
            (reduce (fn [m n] (update m (node-key g n) (fnil conj #{}) id)) m (eg/nodes g id)))
          {} ids))

(defn- child-keys
  "How the child class at a node's position can be told apart: the class
  itself, and the index key of each of its nodes."
  [g child]
  (let [c (eg/find g child)]
    (cons [:class c] (distinct (map #(node-key g %) (eg/nodes g c))))))

(defn- add-child-keys [g id]
  (fn [m n]
    (let [k (node-key g n)]
      (reduce (fn [m i]
                (reduce (fn [m ck] (let [kk [k i ck]] (assoc! m kk (conj (get m kk #{}) id))))
                        m (child-keys g (nth n i))))
              m (range 2 (count n))))))

(defn- child-index
  "{[node key, position, child key] classes}: which classes have a node with
  that key whose child at that position has that key.  A pattern whose children
  are concrete only needs to try the classes in every one of its children's
  sets, which on a large tree is a small part of its node key's."
  [g ids]
  (persistent!
   (reduce (fn [m id] (reduce (add-child-keys g id) m (eg/nodes g id)))
           (transient {}) ids)))

(defn- pattern-child-key [g q]
  (case (first q)
    :var nil
    :class [:class (eg/find g (second q))]
    (pattern-key g q)))

(defn- candidate-classes
  "The classes pattern p, of index key key, can match, in id order: those of its
  key narrowed by every concrete child.  Matching still decides; this only
  leaves out classes that cannot match."
  [{:keys [g index children]} p key]
  (let [sets (keep (fn [i] (when-let [ck (pattern-child-key g (nth p i))]
                             (get children [key i ck] #{})))
                   (range 2 (count p)))]
    (sort (if (seq sets)
            (reduce set/intersection (sort-by count sets))
            (get index key)))))

;; --- candidates --------------------------------------------------------------

(defn- sketch
  "A class's shape to depth d, locals blanked, for sorting copies together."
  [{:keys [g ex]} id d]
  (let [n (second (get ex (eg/find g id)))
        op (first n)]
    (cond
      (= :local (first op)) "_"
      (zero? d) "."
      :else (str op (mapv #(sketch {:g g :ex ex} % (dec d)) (subvec n 1))))))

(defn- candidate-pairs
  "Pairs of classes worth anti-unifying: a class with itself when it occurs
  twice, and each class with its next window neighbours in its bucket."
  [{:keys [g] :as ctx} ids window]
  (let [index (node-index g ids)
        sketches (into {} (map (fn [id] [id (sketch ctx id 3)])) ids)]
    (distinct
     (concat
      (for [id ids :when (>= (eg/occurrences g id) 2)] [id id])
      (for [[_ bucket] index
            :let [sorted (vec (sort-by sketches bucket))]
            i (range (count sorted))
            j (range (inc i) (min (count sorted) (+ i 1 window)))]
        [(sorted i) (sorted j)])))))

;; --- scoring -----------------------------------------------------------------

(defn saving
  "What extracting a pattern used uses times saves, in bits.  The pattern is
  {:bits :arity :kind-nodes :per-node}: what its concrete nodes carry, how
  many parameters it takes, how many nodes of its root's kind the code holds,
  and what a node carries on average.  Each use becomes the choice of the new
  function among the nodes of its kind, its arguments staying; the definition
  costs the pattern and, as Stitch counts it, a node per parameter and three
  more for defn, its name and its parameter vector."
  [{:keys [bits arity kind-nodes per-node]} uses]
  (- (* uses (- bits (log2 (/ (double (max kind-nodes uses)) uses))))
     (+ bits (* (+ arity 3) per-node))))

(defn- site [units u]
  (select-keys (nth units u) [:path :name :line]))

(defn- class-tree
  "Every class in the cheapest form of id's class, id first."
  [{:keys [g ex]} id]
  (let [id (eg/find g id)]
    (cons id (mapcat #(class-tree {:g g :ex ex} %) (subvec (second (get ex id)) 1)))))

(declare takes)

(defn- takes-children
  "The ways child patterns ps match child classes cs in turn, threading s, each
  with the classes taken up."
  [ctx ps cs s]
  (reduce (fn [acc [kp kc]]
            (for [[taken s] acc [more s'] (takes ctx kp kc s)] [(into taken more) s']))
          [[[] s]]
          (map vector ps cs)))

(defn- takes
  "The ways pattern p matches class c, extending s, each with the classes the
  match takes up: c and those under p's concrete nodes, not those its variables
  bind.  [[classes s] ...]."
  [{:keys [g] :as ctx} p c s]
  (case (first p)
    :var (map (fn [s] [[] s]) (match g p c s))
    :class (when (= (eg/find g (second p)) (eg/find g c)) [[(class-tree ctx c) s]])
    (for [n (eg/nodes g c)
          :when (= (first n) (first p))
          [taken s'] (takes-children ctx (rest p) (subvec n 1) s)]
      [(into [(eg/find g c)] taken) s'])))

(defn- consumed
  "The classes a match of p at c takes up, one entry per occurrence.  When
  several nodes of c match, the first does, its variables bound as they must be
  for the whole of p."
  [ctx p c]
  (first (first (takes ctx p c {}))))

(defn- shape
  "A pattern's form, size, arity and index key, or nil when it cannot be a
  function or is too small or takes too many parameters to be worth one."
  [{:keys [g opts] :as ctx} p]
  (let [size (pattern-size ctx p)
        key (pattern-key g p)]
    (when (and key (>= size (:min-size opts)))
      (let [form (pattern-form ctx p)
            arity (count (remove (binders form) (variables form)))]
        (when (and (not (malformed? form)) (<= arity (:max-arity opts)))
          {:pattern form :size size :arity arity :key key
           :bits (pattern-bits ctx p)
           :kind-nodes (get (:nodes (:gr ctx)) (ffirst p) 1)
           :per-node (:per-node (:gr ctx))})))))

(defn- scored
  "A pattern with the classes it matches and the code each match takes up, or
  nil if it is not worth naming."
  [{:keys [g] :as ctx} p]
  (when-let [{:keys [key] :as o} (shape ctx p)]
    (let [matched (filter #(and (pos? (eg/occurrences g %)) (seq (match g p % {})))
                          (candidate-classes ctx p key))
          uses (reduce + 0 (map #(eg/occurrences g %) matched))]
      (when (and (>= uses 2) (pos? (saving o uses)))
        (assoc (dissoc o :key)
               :matched (vec matched)
               :consumed (into {} (map (fn [m] [m (consumed ctx p m)])) matched))))))

(defn- left
  "How many of c's occurrences are not yet spent."
  [g spent c]
  (max 0 (- (eg/occurrences g c) (reduce + 0 (vals (get spent c))))))

(defn- live-units
  "The definitions of c's occurrences not yet spent, one entry per occurrence."
  [g spent c]
  (loop [us (eg/units g c) used (get spent c {}) out []]
    (if-let [[u & us] (seq us)]
      (if (pos? (get used u 0))
        (recur us (update used u dec) out)
        (recur us used (conj out u)))
      out)))

(defn- rescore
  "A candidate scored on the code not yet spent, or nil if that is no longer
  worth naming."
  [g spent o]
  (let [live (filter #(pos? (left g spent %)) (:matched o))
        uses (reduce + 0 (map #(left g spent %) live))
        saved (saving o uses)]
    (when (and (>= uses 2) (pos? saved))
      (assoc o :uses uses :saving saved :live live
             :live-units (vec (mapcat #(live-units g spent %) live))))))

(defn- spend
  "spent, {class {unit count}}, with the code a chosen candidate's live matches
  take up added: each class under a match is spent where the match still occurs."
  [g spent o]
  (reduce (fn [spent m]
            (let [us (frequencies (live-units g spent m))]
              (reduce #(update %1 %2 (fnil (partial merge-with +) {}) us)
                      spent (get (:consumed o) m))))
          spent (:live o)))

(defn- reported [units o]
  {:pattern (:pattern o) :size (Math/round (double (:size o))) :arity (:arity o)
   :uses (:uses o) :saving (Math/round (double (:saving o)))
   :sites (vec (distinct (map #(site units %) (:live-units o))))})

(defn- select
  "Up to top opportunities, greedily: the one saving most is taken, the code its
  uses take up is spent, and the rest are scored again on what is left.  This
  stands in for Stitch's rewriting of the corpus after each abstraction: a
  generalization of a taken pattern, or a piece of it, matches only spent code
  and drops out."
  [g units candidates top]
  (loop [chosen [] spent {} pool candidates]
    ;; stable: of equal savings the pattern found first, the one as written
    (let [best (first (sort-by (comp - :saving) (keep #(rescore g spent %) pool)))]
      (if (or (nil? best) (>= (count chosen) top))
        (mapv #(reported units %) chosen)
        (recur (conj chosen best)
               (spend g spent best)
               (remove #(identical? (:pattern %) (:pattern best)) pool))))))

(def ^:private chunk-size
  "Pairs per parallel task: enough that a task outweighs starting it."
  256)

(defn- in-parallel
  "f over xs in chunks run in parallel, in order."
  [f xs]
  (apply concat (pmap #(doall (keep f %)) (partition-all chunk-size xs))))

(defn- all-patterns
  "The patterns of every pair, anti-unified in parallel.  The tasks share the
  memo, which only ever gains entries any of them could have computed, so the
  result does not depend on the order they run in."
  [ctx pairs]
  (apply concat
         (pmap (fn [chunk] (doall (mapcat (fn [[a b]] (anti-unify* ctx a b)) chunk)))
               (partition-all chunk-size pairs))))

(defn- unit-terms
  "Every unit's body forms as terms, each with its unit's index: [[i term] ...]."
  [units]
  (vec (for [[i u] (map-indexed vector units)
             :let [locals (into (tokens/locals (:body u))
                                (mapcat tokens/bound-symbols (:param-vectors u)))]
             form (:body u)]
         [i (encode locals form)])))

(defn- unit-graph
  "The e-graph of every unit's body, each form counted and noted as in its unit."
  [terms]
  (reduce (fn [g [i t]] (first (eg/add-term g t i))) eg/empty-graph terms))

(defn opportunities
  "The abstractions worth extracting from units, most saving first.  A unit is
  {:path :name :line :param-vectors :body}.  Each opportunity is {:pattern
  :size :arity :uses :saving :sites}, sites the definitions it occurs in."
  [units opts]
  (let [opts (merge defaults opts)
        units (vec units)
        terms (unit-terms units)
        g (saturate (unit-graph terms) opts)
        ctx (assoc (context g opts) :gr (grammar (map second terms)))
        ids (filter #(and (pos? (eg/occurrences g %))
                          (>= (class-size ctx %) (:min-size opts)))
                    (eg/class-ids g))
        ctx (assoc ctx
                   :index (node-index g (eg/class-ids g))
                   :children (child-index g (eg/class-ids g))
                   :opts opts)
        patterns (distinct (map number-holes (all-patterns ctx (candidate-pairs ctx ids (:window opts)))))]
    (select g units (in-parallel #(scored ctx %) patterns) (:top opts))))
