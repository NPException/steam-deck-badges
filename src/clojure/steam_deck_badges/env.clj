(ns steam-deck-badges.env
  "Environment variables, including those from a `.env` file in the working directory.
   The JVM can't change its own environment, so the variables from the file are kept here,
   and `getenv` looks them up. Variables of the real environment take precedence over the file."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))


;; the variables read from the .env file
(defonce ^:private dotenv+ (atom {}))


(defn ^:private unquote-value
  "Removes matching single or double quotes around a value."
  [^String value]
  (if (and (>= (count value) 2)
           (#{\" \'} (first value))
           (= (first value) (last value)))
    (subs value 1 (dec (count value)))
    value))


(defn ^:private parse-dotenv
  "Parses the lines `NAME=value` of a .env file into a map. Ignores blank lines, comments starting with `#`,
   lines without `=`, and an `export ` in front of the name. Values may be quoted."
  [text]
  (into {}
    (for [line (str/split-lines text)
          :let [line (str/trim line)
                [_ var-name value] (re-matches #"(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=(.*)" line)]
          :when (and var-name (not (str/starts-with? line "#")))]
      [var-name (unquote-value (str/trim value))])))


(defn load-dotenv!
  "Reads the .env file in the working directory, if there is one."
  []
  (let [file (io/file ".env")]
    (when (.isFile file)
      (let [variables (parse-dotenv (slurp file))]
        (reset! dotenv+ variables)
        (println "Read" (count variables) "environment variables from" (.getAbsolutePath file))))))


(defn getenv
  "Returns the value of the environment variable, from the real environment or else from the .env file."
  ^String [var-name]
  (or (System/getenv var-name)
      (get @dotenv+ var-name)))
