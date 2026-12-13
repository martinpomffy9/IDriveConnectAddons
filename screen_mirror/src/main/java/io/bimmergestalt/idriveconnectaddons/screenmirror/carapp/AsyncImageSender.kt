package io.bimmergestalt.idriveconnectaddons.screenmirror.carapp

import android.util.Log
import de.bmw.idrive.RemoteBMWRemotingServer
import io.bimmergestalt.idriveconnectaddons.screenmirror.TAG
import org.apache.etch.bindings.java.support.Mailbox
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hands image data to the car without waiting for it to answer.
 *
 * The usual RHMI path blocks until the car acknowledges every single frame,
 * which leaves the link idle while the car renders. Etch's async side starts
 * the call and reports back through a mailbox, so the next frame can already
 * be on its way while the car is still busy with the previous one.
 */
class AsyncImageSender(private val remoteServer: RemoteBMWRemotingServer,
                       private val rhmiHandle: Int,
                       private val modelId: Int) {

    /** Starts the transfer; [onDelivered] runs when the car has answered */
    fun send(data: ByteArray, onDelivered: () -> Unit) {
        val finished = AtomicBoolean(false)
        val complete = {
            if (finished.compareAndSet(false, true)) {
                onDelivered()
            }
        }
        val mailbox = try {
            synchronized(remoteServer) {
                remoteServer._async._begin_rhmi_setData(rhmiHandle, modelId, data)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start the image transfer", e)
            complete()
            return
        }
        mailbox.registerNotify(object : Mailbox.Notify {
            override fun mailboxStatus(mailbox: Mailbox?, state: Any?, closed: Boolean) {
                if (mailbox == null) {
                    complete()
                    return
                }
                if (mailbox.isFull || closed) {
                    try {
                        mailbox.closeDelivery()
                    } catch (e: Exception) {
                        // already closed, nothing to do
                    }
                    mailbox.unregisterNotify(this)
                    complete()
                }
            }
        }, null, MAILBOX_TIMEOUT)
    }

    companion object {
        /** Give up on an unanswered frame rather than stalling the pipeline */
        const val MAILBOX_TIMEOUT = 5000
    }
}
