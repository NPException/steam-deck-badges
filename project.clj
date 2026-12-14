(defproject steam-deck-badges "0.1.0-SNAPSHOT"
  :global-vars {*warn-on-reflection* true
                *unchecked-math* :warn-on-boxed}
  :dependencies [[org.clojure/clojure "1.13.0-alpha12"]
                 [org.clojure/data.json "2.5.2"]
                 [http-kit "2.9.0"]
                 [metosin/reitit "0.11.0"]
                 [org.clj-commons/hickory "0.7.8"]
                 ;; java dependencies
                 [com.github.ben-manes.caffeine/caffeine "3.3.1"]]
  :source-paths      ["src/clojure"]
  :java-source-paths ["src/java"]
  :main ^:skip-aot steam-deck-badges.core
  :target-path "target/%s"
  :profiles {:uberjar {:aot :all
                       :jvm-opts ["-Dclojure.compiler.direct-linking=true"]}})
