package com.sebialex.agent.obd.storage

import android.content.Context

/**
 * Process-wide handle to the trip journal, so code without a Context (the agent tool
 * executor) can read stored trips. Initialized once from [com.sebialex.agent.AgentApplication].
 */
object TripStore {
    @Volatile
    var db: TripDb? = null
        private set

    fun init(context: Context) {
        if (db == null) synchronized(this) { if (db == null) db = TripDb(context.applicationContext) }
    }
}
