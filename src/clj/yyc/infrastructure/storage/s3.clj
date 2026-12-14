(ns yyc.infrastructure.storage.s3
  "Object storage. File bytes never enter Datahike.
   When no bucket is configured, the local filesystem is the stand-in.
   The document entity stores :document/storage-key only."
  (:require [clojure.java.io :as io])
  (:import [java.util Base64]))

(defn- root [path]
  (doto (io/file path) (.mkdirs)))

(defn put-bytes!
  "Writes bytes under storage-key. Returns the key."
  [root-path storage-key content]
  (let [file (io/file (root root-path) storage-key)]
    (.mkdirs (.getParentFile file))
    (with-open [out (io/output-stream file)]
      (.write out ^bytes content))
    storage-key))

(defn get-bytes
  [root-path storage-key]
  (let [file (io/file root-path storage-key)]
    (when (.isFile file)
      (let [buf (byte-array (.length file))]
        (with-open [in (io/input-stream file)]
          (.read in buf))
        buf))))

(defn decode-base64 [s]
  (when (string? s)
    (.decode (Base64/getDecoder) ^String s)))

(defn encode-base64 [bytes]
  (when bytes
    (.encodeToString (Base64/getEncoder) ^bytes bytes)))
