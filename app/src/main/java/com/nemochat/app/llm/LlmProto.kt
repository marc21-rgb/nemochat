package com.nemochat.app.llm

/** Protocolo (Messenger) entre la app y el proceso del motor (:llm). */
object LlmProto {
    // app -> servicio
    const val MSG_LOAD = 1       // path:String, nCtx:Int, threads:Int, rid:Int, libDir:String, cpus:Int[], pin:Boolean, gpu:Boolean, turbo:Boolean
    const val MSG_GENERATE = 2   // gid:Int, roles:String[], contents:String[], maxTokens, temp, topP, topK
    const val MSG_STOP = 3
    const val MSG_UNLOAD = 4

    // servicio -> app
    const val R_LOADED = 11      // rid:Int, ok:Boolean, error:String, sys:String
    const val R_TOKEN = 12       // gid:Int, t:String
    const val R_DONE = 13        // gid:Int, rc:Int, error:String, tokens:Int, genMs:Long, ttftMs:Long
}
