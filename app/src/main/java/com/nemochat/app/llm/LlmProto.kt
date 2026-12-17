package com.nemochat.app.llm

/** Protocolo (Messenger) entre la app y el proceso del motor (:llm). */
object LlmProto {
    // app -> servicio
    const val MSG_LOAD = 1       // path:String, nCtx:Int, threads:Int, rid:Int, libDir:String, auto:Boolean
    const val MSG_GENERATE = 2   // gid:Int, roles:String[], contents:String[], maxTokens, temp, topP, topK, repeat
    const val MSG_STOP = 3
    const val MSG_UNLOAD = 4
    const val MSG_SAVE_STATE = 5 // path:String  (guarda la memoria de la conversación en disco)
    const val MSG_LOAD_STATE = 6 // path:String  (la recupera del disco)

    // servicio -> app
    const val R_LOADED = 11      // rid:Int, ok:Boolean, error:String, sys:String
    const val R_TOKEN = 12       // gid:Int, t:String
    const val R_PROGRESS = 14    // gid:Int, done:Int, total:Int (avance al leer un prompt largo)
    const val R_DONE = 13        // gid:Int, rc:Int, error:String, tokens:Int, genMs:Long, ttftMs:Long
}
