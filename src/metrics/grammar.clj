(ns metrics.grammar
  "The code's own grammar, as Allamanis and Sutton's idiom mining starts from
  (Mining idioms from source code, FSE 2014; and with Barr, Bird, Devanbu and
  Marron, Mining semantic loop idioms, TSE 2018): how likely each label of a
  term is where it stands, fitted to the code analyzed.  Abstraction search
  weighs a pattern by it, so syntax the grammar all but dictates, and shapes
  the code is full of, are worth little next to code that says something.

  The context is the parent's kind (list, vector, map, set) and the child's
  slot, not the parent's head: conditioned on the head, a function called only
  at a pattern's uses would make its own arguments certain, and the pattern
  would carry nothing.  Terms are metrics.abstraction's: [label child ...],
  a label [kind ...].")

(defn- label-of
  "A term node's label as the grammar counts it: every local is one label, its
  name meaning nothing outside the definition that binds it."
  [l]
  (if (= :local (first l)) [:local] l))

(defn log2
  "The base-2 logarithm of x."
  [x]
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

(defn fit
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
        bits-of (fn [[[k i] n]] (log2 (/ (double (places [k i])) n)))
        child (into {} (map (fn [[key :as e]] [key (bits-of e)])) filled)
        weight (reduce + 0 (vals filled))]
    {:child child
     :own (into {} (map (fn [[l n]] [l (log2 (/ (double (nodes (first l))) n))])) labels)
     :nodes nodes
     :per-node (if (pos? weight)
                 (/ (reduce + 0.0 (map (fn [[key n]] (* n (child key))) filled)) weight)
                 0.0)}))

(defn bits
  "The bits of label l as child i of a node of kind k."
  [gr k i l]
  (get (:child gr) [k i (label-of l)] 0.0))

(defn own
  "The bits of label l given only its kind."
  [gr l]
  (get (:own gr) (label-of l) 0.0))
