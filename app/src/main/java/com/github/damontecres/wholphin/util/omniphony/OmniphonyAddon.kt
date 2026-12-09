// SPDX-License-Identifier: GPL-2.0-or-later
package com.github.damontecres.wholphin.util.omniphony

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import timber.log.Timber
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The Omniphony add-on, a separate app ([PACKAGE]) that renders spatial audio for headphones with Omniphony's engine.
 * Each [OmniphonySession] is one of the add-on's helper programs, reached only through the two pipes its service hands
 * over: nothing of Omniphony's runs in Wholphin's process or as Wholphin. Without the add-on (or with one that speaks
 * another version of the messages) [isAvailable] is false and nothing changes.
 */
object OmniphonyAddon {
    const val PACKAGE = "io.github.en6ads.omniphony"
    private const val ACTION = "$PACKAGE.RENDER"
    private const val DESCRIPTOR = "$PACKAGE.Renderer"
    private const val PROTOCOL_KEY = "$PACKAGE.PROTOCOL"

    /** The version of the add-on's messages ([OmniphonySession]) that Wholphin speaks. */
    private const val PROTOCOL = 1
    private const val INFO = IBinder.FIRST_CALL_TRANSACTION
    private const val OPEN = IBinder.FIRST_CALL_TRANSACTION + 1
    private const val CONNECT_TIMEOUT_MS = 3_000L

    private val lock = ReentrantLock()
    private val connected = lock.newCondition()
    private var binder: IBinder? = null
    private var bound = false
    private var appContext: Context? = null

    /** The engine's version and build, once the add-on has said. */
    @Volatile
    var version: String? = null
        private set

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName,
                service: IBinder,
            ) {
                lock.withLock {
                    binder = service
                    connected.signalAll()
                }
            }

            // The add-on's process ended: Android starts it again and connects anew
            override fun onServiceDisconnected(name: ComponentName) {
                lock.withLock { binder = null }
            }

            // The add-on was updated or removed: bound again when next needed
            override fun onBindingDied(name: ComponentName) {
                lock.withLock {
                    binder = null
                    bound = false
                    appContext?.unbindService(this)
                }
            }
        }

    /** Whether the add-on is installed and speaks Wholphin's version of the messages. Quick: it does not bind. */
    fun isAvailable(context: Context): Boolean =
        try {
            val info = context.packageManager.getApplicationInfo(PACKAGE, PackageManager.GET_META_DATA)
            info.metaData?.getInt(PROTOCOL_KEY) == PROTOCOL
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }

    /**
     * Binds the add-on's service if it is not bound already, so that it is ready when a session opens. Once bound it
     * stays bound while Wholphin runs; the add-on's process then holds no more than the service until a session opens.
     */
    fun connect(context: Context) {
        lock.withLock {
            if (bound) return
            val app = context.applicationContext
            appContext = app
            bound = app.bindService(Intent(ACTION).setPackage(PACKAGE), connection, Context.BIND_AUTO_CREATE)
            if (!bound) Timber.w("Omniphony: the add-on's service could not be bound")
        }
    }

    /**
     * Opens a session in a helper of the add-on's: [codec] (truehd, eac3 or dts, or pcm for audio the player decoded
     * itself) at [sampleRate], with the engine's [config] (YAML). Null when the add-on does not answer or the session
     * does not start. It waits for the add-on's service, so never call it on the main thread, which delivers the
     * connection.
     */
    fun open(
        context: Context,
        codec: String,
        sampleRate: Int,
        config: String,
    ): OmniphonySession? {
        val service = service(context) ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        val pipes =
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                service.transact(OPEN, data, reply, 0)
                val status = reply.readInt()
                if (status != 0) {
                    Timber.w("Omniphony: the add-on started no helper (%d)", status)
                    return null
                }
                // The pipe the requests go into and the one the replies come out of
                reply.readFileDescriptor() to reply.readFileDescriptor()
            } catch (e: RemoteException) {
                Timber.w(e, "Omniphony: the add-on did not open a session")
                return null
            } finally {
                data.recycle()
                reply.recycle()
            }
        val (requests, replies) = pipes
        if (requests == null || replies == null) {
            requests?.close()
            replies?.close()
            return null
        }
        return OmniphonySession.open(
            ParcelFileDescriptor.AutoCloseOutputStream(requests),
            ParcelFileDescriptor.AutoCloseInputStream(replies),
            codec,
            sampleRate,
            config,
        )
    }

    /** The add-on's service, bound and answering, waited for up to [CONNECT_TIMEOUT_MS]; null when it is not. */
    private fun service(context: Context): IBinder? {
        connect(context)
        val service =
            lock.withLock {
                val until = SystemClock.elapsedRealtime() + CONNECT_TIMEOUT_MS
                while (binder?.isBinderAlive != true) {
                    val left = until - SystemClock.elapsedRealtime()
                    if (left <= 0 || !bound) {
                        Timber.w("Omniphony: the add-on did not answer")
                        return null
                    }
                    try {
                        connected.await(left, TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
                binder
            } ?: return null
        if (version == null) info(service)
        return service
    }

    private fun info(service: IBinder) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            service.transact(INFO, data, reply, 0)
            val protocol = reply.readInt()
            version = reply.readString()
            Timber.i("Omniphony %s, from the add-on (messages version %d)", version, protocol)
        } catch (e: RemoteException) {
            Timber.w(e, "Omniphony: the add-on did not say its version")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
