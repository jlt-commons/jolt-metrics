(ns metrics.abstraction-test
  "Behaviour tests for abstraction search: encoding forms as terms, saturating
  with the sugar rules, anti-unifying e-classes and scoring what is found."
  (:require [clojure.edn]
            [clojure.test :refer [deftest is testing]]
            [metrics.abstraction :as ab]
            [metrics.egraph :as eg]
            [metrics.grammar :as grammar]
            [metrics.scheme.reader :as scheme]))

(defn- unit [n params & forms]
  {:path "a.clj" :name n :line 1 :param-vectors [params] :body (vec forms)})

(deftest encodes-locals-strings-and-literals
  (is (= [[:list 3] [[:sym "str"]] [[:local "x"]] [[:str "hi"]]]
         (ab/encode '#{x} '(str x "hi"))))
  (is (= [[:list 2] [[:sym "inc"]] [[:lit "1"]]]
         (ab/encode #{} '(clojure.core/inc 1))))
  (is (= [[:list 2] [[:sym "fn"]] [[:vec 0]]]
         (ab/encode #{} '(fn* []))) "fn* reads as fn"))

(deftest different-strings-are-parameters
  (let [units [(unit "a" '[] '(section "Hotspots" (render-table :hot (rows 1) [:p "none"])))
               (unit "b" '[] '(section "Unusual" (render-table :odd (rows 2) [:p "none"])))
               (unit "c" '[] '(section "Queue" (render-table :queue (rows 3) [:p "none"])))]
        top (first (ab/opportunities units {:min-size 6}))]
    (is (= '(section ?a (render-table ?b (rows ?c) [:p "none"])) (:pattern top)))))

(deftest one-code-shape-is-reported-once
  ;; its generalizations match the same code, so once it is taken they save nothing
  (let [units (for [[n k] [["a" 'x] ["b" 'y] ["c" 'z] ["d" 'w]]]
                (unit n '[f] (list 'and (list 'seq? 'f) (list '= (list 'quote k) (list 'first 'f)))))
        found (ab/opportunities units {:min-size 6})]
    (is (= 1 (count found)))
    (is (= 4 (:uses (first found))))))

(defn- same-class? [forms a b]
  (let [[g ids] (reduce (fn [[g ids] f]
                          (let [[g id] (eg/add-term g (ab/encode '#{x y} f))]
                            [g (conj ids id)]))
                        [eg/empty-graph []] forms)
        g (ab/saturate g {})]
    (= (eg/find g (ids a)) (eg/find g (ids b)))))

(deftest sugar-rules-make-equal-classes
  (testing "thread-first"
    (is (same-class? ['(-> x (f 1) g) '(g (f x 1))] 0 1)))
  (testing "thread-last"
    (is (same-class? ['(->> x (map f) (filter p)) '(filter p (map f x))] 0 1)))
  (testing "when is a one-armed if"
    (is (same-class? ['(when x (f y)) '(if x (f y))] 0 1)))
  (testing "when-not and if-not negate"
    (is (same-class? ['(when-not x (f y)) '(if (not x) (f y))] 0 1))
    (is (same-class? ['(if-not x 1 2) '(if (not x) 1 2)] 0 1)))
  (testing "an explicit nil else"
    (is (same-class? ['(if x (f y) nil) '(if x (f y))] 0 1))))

(deftest anti-unification-reuses-a-variable-for-a-repeated-pair
  ;; Plotkin: the same pair of subterms generalizes to the same variable
  (let [[g a] (eg/add-term eg/empty-graph (ab/encode '#{a} '(let [a (f 1)] (g a a))))
        [g b] (eg/add-term g (ab/encode '#{b} '(let [b (f 2)] (g b b))))
        ps (ab/anti-unify g a b {})]
    (is (some #{'(let [?a (f ?b)] (g ?a ?a))} (map #(ab/render g %) ps)))))

(deftest a-local-never-stays-concrete
  (let [[g a] (eg/add-term eg/empty-graph (ab/encode '#{x} '(inc x)))
        ps (ab/anti-unify g a a {})]
    (is (= ['(inc ?a)] (map #(ab/render g %) ps)))))

(def ^:private shared
  "Three definitions that build the same map from different inputs."
  [(unit "a" '[m] '(assoc m :status (compute-status (:x m) :ready) :updated (now)))
   (unit "b" '[r] '(assoc r :status (compute-status (:y r) :ready) :updated (now)))
   (unit "c" '[q] '(assoc q :status (compute-status (:z q) :ready) :updated (now)))])

(deftest finds-a-shared-abstraction
  (let [[top] (ab/opportunities shared {:min-size 6})]
    (is (= 3 (:uses top)))
    ;; the least general generalization: the keyword lookup stays a call
    (is (= '(assoc ?a :status (compute-status (?b ?a) :ready) :updated (now)) (:pattern top)))
    (is (= 2 (:arity top)))
    (is (pos? (:saving top)))
    (is (= #{"a" "b" "c"} (set (map :name (:sites top)))))))

(deftest finds-it-through-the-sugar
  (let [units [(unit "a" '[m] '(-> m (assoc :status (compute-status (:x m) :ready)) (assoc :updated (now))))
               (unit "b" '[r] '(assoc (assoc r :status (compute-status (:y r) :ready)) :updated (now)))]
        found (ab/opportunities units {:min-size 6})]
    (is (some #(and (= 2 (:uses %)) (= #{"a" "b"} (set (map :name (:sites %))))) found))))

(deftest binders-are-not-parameters
  (let [units [(unit "a" '[] '(let [v (load-it 1)] (when v (save v :fast))))
               (unit "b" '[] '(let [w (load-it 2)] (when w (save w :fast))))]
        top (first (ab/opportunities units {:min-size 4}))]
    (is (= '(let [?a (load-it ?b)] (when ?a (save ?a :fast))) (:pattern top)))
    (is (= 1 (:arity top)))))

(deftest one-occurrence-is-no-opportunity
  (is (empty? (ab/opportunities [(first shared)] {:min-size 6}))))

(deftest reports-the-sugar-as-written
  (let [units (for [n ["a" "b" "c"]]
                (unit n '[u x] (list 'when-not '(skip? u :lens) (list 'compute (symbol n) 'x 1 2))))
        top (first (ab/opportunities units {:min-size 6}))]
    (is (= '(when-not (skip? ?a :lens) (compute ?b ?c 1 2)) (:pattern top)))))

(deftest a-binding-vector-is-never-a-variable
  (let [units (for [[n bs] [["a" '[x 1]] ["b" '[y 2 z 3]] ["c" '[w (f 4)]]]]
                (unit n '[] (list 'let bs '[{:loc :here :range (meta (node :here))}])))
        found (ab/opportunities units {:min-size 4})]
    (is (not-any? #(and (seq? (:pattern %)) (= 'let (first (:pattern %))) (symbol? (second (:pattern %))))
                  found))))

(deftest a-pair-gives-the-same-patterns-whatever-came-before
  ;; the memo is shared by every pair, run in parallel: a pair first met deep
  ;; inside another, with little depth left, must not cut it short later
  (let [enc #(ab/encode #{} %)
        [g a] (eg/add-term eg/empty-graph (enc '(w (f (g (h (i 1)))))))
        [g b] (eg/add-term g (enc '(w (f (g (h (i 2)))))))
        [g x] (eg/add-term g (enc '(f (g (h (i 1))))))
        [g y] (eg/add-term g (enc '(f (g (h (i 2))))))
        context #'ab/context
        au #'ab/anti-unify*
        fresh (au (context g {:depth 3}) x y)
        ctx (context g {:depth 3})
        _ (au ctx a b)]
    (is (= (map #(ab/render g %) fresh) (map #(ab/render g %) (au ctx x y))))))

(deftest every-use-is-a-site
  ;; c's if-not is smaller as written than the pattern it matches through its
  ;; expansion, so it must not be too small to note where it occurs
  (let [units [(unit "a" '[x] '(if (not (p x 2)) (a 1 2) (b 2 3)))
               (unit "b" '[y] '(if (not (p y 2)) (a 1 2) (b 2 3)))
               (unit "c" '[z] '(if-not (p z 2) (a 1 2) (b 2 3)))]
        found (ab/opportunities units {:min-size 15})]
    (is (seq found))
    (doseq [o found]
      (is (= (:uses o) (count (:sites o))) (pr-str o)))))

(deftest a-match-takes-up-the-code-its-bindings-agree-on
  ;; x = (f a (h b)) = (f a (h a)); (f ?a (h ?a)) matches only through the
  ;; second, so a use of it takes up (h a), never (h b)
  (let [enc #(ab/encode #{} %)
        [g x] (eg/add-term eg/empty-graph (enc '(f a (h b))))
        [g y] (eg/add-term g (enc '(f a (h a))))
        [g hb] (eg/add-term g (enc '(h b)))
        [g ha] (eg/add-term g (enc '(h a)))
        g (eg/rebuild (eg/union g x y))
        sym (fn [s] (some #(when (= #{[[:sym s]]} (eg/nodes g %)) %) (eg/class-ids g)))
        p [[:list 3] [:class (sym "f")] [:var 0] [[:list 2] [:class (sym "h")] [:var 0]]]
        ctx (assoc (#'ab/context g {}) :opts ab/defaults)
        taken (set (#'ab/consumed ctx {:binder-vars #{}} p x))]
    (is (contains? taken (eg/find g ha)))
    (is (not (contains? taken (eg/find g hb))))))

(deftest sites-are-the-uses-still-left
  ;; the inner shape is taken up inside the outer one in a, b and c, so what
  ;; is left of it is in d, e and f alone.  Two uses of a shape this full of
  ;; what the code always holds would carry too few bits to pay for a function
  (let [inner '(inner :k 1 2 3 4 5 6)
        outer (list 'outer 1 2 3 4 5 6 7 inner)
        units (concat (for [n ["a" "b" "c"]] (unit n '[] outer))
                      (for [n ["d" "e" "f"]] (unit n '[] inner)))
        found (ab/opportunities units {:min-size 6})
        o (first (filter #(= inner (:pattern %)) found))]
    (is (some? o))
    (is (= 3 (:uses o)))
    (is (= #{"d" "e" "f"} (set (map :name (:sites o)))))))

(deftest a-regex-in-a-pattern-reads-back-as-edn
  ;; edn has no regex literal, and the EDN report prints patterns as they are
  (let [units (for [[n x] [["a" 'x] ["b" 'y] ["c" 'z]]]
                (unit n [x] (list 'some (list 'partial 're-find #"^/(\d+)") (list 'paths x :all))))
        top (first (ab/opportunities units {:min-size 6}))]
    (is (some? top))
    (is (= (:pattern top) (clojure.edn/read-string (pr-str (:pattern top)))))
    (is (some #{'(re-pattern "^/(\\d+)")} (tree-seq coll? seq (:pattern top))))))

(deftest a-scheme-atom-in-a-pattern-reads-back-as-edn
  ;; the Scheme reader keeps characters and numbers as symbols: 0 is fine edn,
  ;; but #\\L and #x1F are not
  (let [units (for [[n x] [["a" 's] ["b" 't] ["c" 'u]]]
                (unit n [x] (first (scheme/read-forms
                                    (str "(memv (string-ref " x " #x1F 0) '(#\\L #\\[ #\\space))")))))
        top (first (ab/opportunities units {:min-size 6}))
        text (pr-str (:pattern top))]
    (is (some? top))
    (is (= text (pr-str (clojure.edn/read-string text))))
    (is (some #{(symbol "0")} (tree-seq coll? seq (:pattern top))))
    (is (= #{'(symbol "#\\L") '(symbol "#\\[") '(symbol "#\\space") '(symbol "#x1F")}
           (set (filter #(and (seq? %) (= 'symbol (first %)))
                        (tree-seq coll? seq (:pattern top))))))))

(deftest the-child-index-only-leaves-out-classes-that-cannot-match
  ;; every pattern tried against every class of its node key, as before the index
  (let [units (for [i (range 12)]
                (unit (str "u" i) '[m]
                      (list 'section (str "S" (mod i 3))
                            (list 'render-table (keyword (str "k" (mod i 4))) '(rows m) [:p "none"]))
                      (list 'when '(seq m) (list 'swap! 'state 'assoc (keyword (str "j" (mod i 2))) 'm))))
        everything (fn [{:keys [index]} _ key] (sort (get index key)))]
    (is (= (with-redefs [ab/candidate-classes everything] (ab/opportunities units {:min-size 4}))
           (ab/opportunities units {:min-size 4})))
    (is (seq (ab/opportunities units {:min-size 4})))))

(deftest the-grammar-counts-what-a-label-says-where-it-stands
  (let [gr (grammar/fit (map #(ab/encode '#{x y} %)
                            ['(let [x 1] x) '(let [y 2] y) '(h [3 4] 5)]))
        child (:child gr)]
    (testing "a label every node of its place holds says nothing"
      (is (zero? (child [:list 1 [:vec 2]]))))
    (testing "a rarer label says more"
      (is (< (child [:list 0 [:sym "let"]]) (child [:list 0 [:sym "h"]]))))
    (testing "locals are one label, whatever their names"
      (is (contains? child [:list 2 [:local]]))
      (is (not-any? #(= :local (first (nth % 2))) (remove #(= [:local] (nth % 2)) (keys child)))))
    (is (pos? (:per-node gr)))))

(deftest a-shape-the-code-is-full-of-saves-less
  ;; both patterns have eight nodes, one parameter and three uses, so counted in
  ;; nodes they would tie; but the code is full of (assoc _ :a 1 ...), so the
  ;; assoc shape carries fewer bits than the widget shape
  (let [filler (for [i (range 12)] (unit (str "f" i) '[x] '(assoc x :a 1) '(assoc x :b 2)))
        uses (for [[n v] [["a" 'p] ["b" 'q] ["c" 'r]]]
               (unit n [v] (list 'assoc v :a 1 :b 2 :c 3)
                     (list 'render-widget v :frame 7 :glyph "q" :tint 9)))
        found (ab/opportunities (concat filler uses) {:min-size 6})
        saving (into {} (map (juxt (comp first :pattern) :saving)) found)]
    (is (= 'render-widget (first (:pattern (first found)))))
    (is (contains? saving 'assoc))
    (is (< (saving 'assoc) (saving 'render-widget)))))

(deftest saving-is-what-the-uses-save-less-choosing-the-function-and-its-definition
  ;; dotnet-metrics' worked example: 4 × (40 − log2 (1024 / 4)) − (40 + 4 × 2)
  (is (== 80.0 (ab/saving {:bits 40.0 :kind-nodes 1024 :per-node 2.0 :arity 1} 4)))
  (is (neg? (ab/saving {:bits 10.0 :kind-nodes 1024 :per-node 2.0 :arity 4} 2))
      "two small uses don't pay"))

(deftest a-parameter-never-needs-a-local-the-pattern-binds
  ;; ?c would be (inc v), [w] and {:k u}: code over the let's own local, which
  ;; no caller could pass in
  (let [units [(unit "a" '[] '(let [v (load-it :store 1)] (save-it :store v (inc v) :fast)))
               (unit "b" '[] '(let [w (load-it :store 2)] (save-it :store w [w] :fast)))
               (unit "c" '[] '(let [u (load-it :store 3)] (save-it :store u {:k u} :fast)))]]
    (is (not-any? #(= '(let [?a (load-it :store ?b)] (save-it :store ?a ?c :fast)) (:pattern %))
                  (ab/opportunities units {:min-size 6})))))

(deftest overlapping-matches-of-a-pattern-count-once
  ;; in (w (w (w x))) the doubled shape matches twice, sharing the middle w:
  ;; only one of them can become a call
  (let [w (fn [x] (list 'wrap-it :frame 7 :glyph "q" x))
        units (concat (for [n ["a" "b" "c"]] (unit n '[x] (w (w (w 'x)))))
                      (for [i (range 30)]
                        (unit (str "f" i) '[] (list 'other (keyword (str "k" i)) i (str i)))))
        doubled (w (w '?a))
        found (ab/opportunities units {:min-size 4})]
    (is (= [(w '?a) 9] ((juxt :pattern :uses) (first found))) "every link, once")
    (doseq [o found :when (= doubled (:pattern o))]
      (is (<= (:uses o) 3)))))
