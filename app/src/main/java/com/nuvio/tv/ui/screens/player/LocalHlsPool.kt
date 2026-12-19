package com.nuvio.tv.ui.screens.player

import android.util.LruCache
import kotlinx.coroutines.*
import okhttp3.*
import java.io.*
import java.net.*
import java.util.concurrent.*

object LocalHlsPool {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 4 })
        .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
        .build()
    private val cache = object : LruCache<String, ByteArray>(8 * 1024 * 1024) {
        override fun sizeOf(k: String, v: ByteArray) = v.size
    }
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private var srv: ServerSocket? = null
    private var port = 0
