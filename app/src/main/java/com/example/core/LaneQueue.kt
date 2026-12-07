package com.example.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * OpenClaw Serial Lane Queue:
 * Guarantees sequential execution per logical lane (e.g. "gateway", "memory", "voice", "ui")
 * so concurrent triggers never race on Markdown files, Room state, or UI accessibility gestures.
 */
class LaneQueue {

    companion object {
        const val LANE_GATEWAY = "gateway"
        const val LANE_MEMORY = "memory"
        const val LANE_OTA = "ota"
        const val LANE_BACKUP = "backup"
    }

    private val lanes = ConcurrentHashMap<String, Mutex>()

    private fun mutexFor(lane: String): Mutex {
        return lanes.getOrPut(lane) { Mutex() }
    }

    suspend fun <T> enqueue(lane: String = LANE_GATEWAY, block: suspend () -> T): T {
        return mutexFor(lane).withLock {
            block()
        }
    }
}
