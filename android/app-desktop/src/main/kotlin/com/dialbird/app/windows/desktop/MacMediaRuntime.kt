package com.dialbird.app.windows.desktop

import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal enum class MacRemoteCommand(val selector: String, private val button: Int) {
    PLAY("playCommand", 0),
    PAUSE("pauseCommand", 1),
    STOP("stopCommand", 2),
    NEXT("nextTrackCommand", 6),
    PREVIOUS("previousTrackCommand", 7),
    TOGGLE("togglePlayPauseCommand", -1);

    fun resolve(state: WindowsSystemMediaControls.MediaState): Int? = when {
        !state.active -> null
        (this == NEXT || this == PREVIOUS) && !state.canSkip -> null
        this == TOGGLE -> if (state.isPlaying) PAUSE.button else PLAY.button
        else -> button
    }
}

/** Only loaded by the macOS bridge. All calls on the media worker get their own autorelease pool. */
internal object MacMediaRuntime {
    interface Objc : Library {
        fun objc_getClass(name: String): Pointer?
        fun sel_registerName(name: String): Pointer?
        fun objc_allocateClassPair(parent: Pointer, name: String, extraBytes: Long): Pointer?
        fun objc_registerClassPair(cls: Pointer)
        fun objc_disposeClassPair(cls: Pointer)
        fun class_addMethod(cls: Pointer, selector: Pointer, implementation: Pointer, types: String): Byte
    }

    // Keep the framework loaded while the registered target class and its selectors exist.
    val media: NativeLibrary = NativeLibrary.getInstance("/System/Library/Frameworks/MediaPlayer.framework/MediaPlayer")
    val objc: Objc = Native.load("objc", Objc::class.java)
    val send: Function = NativeLibrary.getInstance("objc").getFunction("objc_msgSend")

    private fun sel(name: String) = checkNotNull(objc.sel_registerName(name))
    private fun cls(name: String) = checkNotNull(objc.objc_getClass(name))
    private fun get(receiver: Pointer, selector: String): Pointer =
        checkNotNull(send.invokePointer(arrayOf(receiver, sel(selector))))

    fun <T> pooled(action: () -> T): T {
        val pool = get(cls("NSAutoreleasePool"), "new")
        try {
            return action()
        } finally {
            send.invokeVoid(arrayOf(pool, sel("drain")))
        }
    }

    private fun interface CommandAction : Callback {
        fun invoke(target: Pointer, selector: Pointer, event: Pointer?): Long
    }

    private val handlers = ConcurrentHashMap<Pointer, (MacRemoteCommand) -> Boolean>()
    private val selectors by lazy {
        MacRemoteCommand.entries.associateBy { sel("dialbird${it.name}:") }
    }

    // ObjC retains the method implementation for the lifetime of the class. Keep one strong
    // JVM reference and route by target identity so a late event cannot affect a new session.
    private val action = CommandAction { target, selector, _ ->
        val delivered = runCatching {
            val command = selectors[selector] ?: return@runCatching false
            handlers[target]?.invoke(command) == true
        }.getOrDefault(false)
        if (delivered) 0L else 200L // MPRemoteCommandHandlerStatusSuccess / CommandFailed
    }

    private val targetClass by lazy {
        val cls = checkNotNull(objc.objc_allocateClassPair(cls("NSObject"), "DialbirdMediaCommandTarget", 0L))
        try {
            val imp = CallbackReference.getFunctionPointer(action)
            for (selector in selectors.keys) {
                // NSInteger return value, self, _cmd, MPRemoteCommandEvent.
                check(objc.class_addMethod(cls, selector, imp, "q@:@").toInt() != 0)
            }
            objc.objc_registerClassPair(cls)
            cls
        } catch (failure: Throwable) {
            objc.objc_disposeClassPair(cls)
            throw failure
        }
    }

    fun register(onButton: (MacRemoteCommand) -> Boolean): Closeable = pooled {
        val center = get(cls("MPRemoteCommandCenter"), "sharedCommandCenter")
        val target = get(targetClass, "new")
        val commands = mutableListOf<Pair<Pointer, Pointer>>()
        val closed = AtomicBoolean(false)
        val subscription = Closeable {
            if (closed.compareAndSet(false, true)) {
                handlers.remove(target)
                pooled {
                    for ((command, selector) in commands) {
                        send.invokeVoid(arrayOf(command, sel("removeTarget:action:"), target, selector))
                    }
                    send.invokeVoid(arrayOf(target, sel("release")))
                }
            }
        }
        try {
            for ((selector, command) in selectors) {
                val remote = get(center, command.selector)
                send.invokeVoid(arrayOf(remote, sel("addTarget:action:"), target, selector))
                commands += remote to selector
            }
            handlers[target] = onButton
            subscription
        } catch (failure: Throwable) {
            subscription.close()
            throw failure
        }
    }
}
