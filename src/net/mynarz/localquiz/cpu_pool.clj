(ns net.mynarz.localquiz.cpu-pool
  (:import (java.util.concurrent Executors ExecutorService)))

(defonce pool
  (Executors/newFixedThreadPool
   (Runtime/.availableProcessors (Runtime/getRuntime))
   ;; Daemon threads, so that idle ones do not keep the JVM from exiting.
   (.. (Thread/ofPlatform) daemon factory)))

(defmacro on-cpu-pool
  "Run `body` on a CPU pool."
  [& body]
  `(deref (ExecutorService/.submit pool ^Callable (fn [] ~@body))))
