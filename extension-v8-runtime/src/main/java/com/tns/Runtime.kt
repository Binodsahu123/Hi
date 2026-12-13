package com.tns

import androidx.annotation.Keep

/**
 * NativeScript JNI bridge compatibility stubs required by libNativeScript.so's JNI_OnLoad
 * (tns::Runtime::OnLoad / tns::JEnv::Init) so that loading libNativeScript.so never triggers
 * a native assert(RUNTIME_CLASS != nullptr) SIGABRT.
 */
@Keep
class Runtime {
    companion object {
        @Keep
        @JvmStatic
        fun getCachedClass(name: String): Class<*> {
            return Class.forName(name.replace('/', '.'))
        }

        @Keep
        @JvmStatic
        fun getUsedMemory(): Long {
            val rt = java.lang.Runtime.getRuntime()
            return rt.totalMemory() - rt.freeMemory()
        }

        @Keep
        @JvmStatic
        external fun generateNewObjectIdCritical(runtimeId: Int): Int

        @Keep
        @JvmStatic
        external fun getCurrentRuntimeIdCritical(): Int

        @Keep
        @JvmStatic
        external fun getPointerSizeCritical(): Int

        @Keep
        @JvmStatic
        external fun notifyGcFast(runtimeId: Int): Boolean

        @Keep
        @JvmStatic
        external fun setManualInstrumentationModeFast(mode: String)

        @Keep
        @JvmStatic
        fun ensureLoaded(): Boolean = true
    }
}

@Keep
class NativeScriptException : RuntimeException {
    @Keep
    constructor() : super()
    @Keep
    constructor(message: String?) : super(message)
    @Keep
    constructor(message: String?, cause: Throwable?) : super(message, cause)
    @Keep
    constructor(cause: Throwable?) : super(cause)
}

@Keep
class Module

@Keep
class NullObject

@Keep
class EventLoopHandler

@Keep
class FrameCallbacks

@Keep
class JavaScriptStackTrace
