package app.tvhome.launcher

import android.util.Log

/**
 * Reflection bridge to the vendor HiSilicon TV API.
 *
 * Confirmed from HitvShare.jar string pool:
 *   - Impl class  : com.hisilicon.android.tvapi.impl.SourceManagerImpl
 *   - Singleton   : static field "sourceManagerImplinstance"  (NOT getInstance())
 *   - Methods     : getCurSourceId(), getAvailSourceList(), selectSource(int)
 *
 * The class is loaded successfully on this firmware (classloader sees it via the
 * <uses-library android:name="com.hisilicon.android.tvapi"> declaration in the
 * manifest), so Class.forName succeeds. Only the singleton access pattern was
 * wrong in the previous version.
 */
object SourceSwitcher {

    private const val TAG = "TVHOME-SRC"
    private const val IMPL = "com.hisilicon.android.tvapi.impl.SourceManagerImpl"

    private var smInstance: Any? = null
    private var smClass: Class<*>? = null

    private fun obtain(): Any? {
        if (smInstance != null) return smInstance
        return try {
            val cls = Class.forName(IMPL)
            smClass = cls

            // Pattern A: static field  "public static SourceManagerImpl sourceManagerImplinstance;"
            val fieldCandidates = listOf(
                "sourceManagerImplinstance",
                "sourceManagerImplInstance",
                "mSourceManagerImpl",
                "INSTANCE",
                "sInstance"
            )
            for (name in fieldCandidates) {
                try {
                    val f = cls.getDeclaredField(name)
                    f.isAccessible = true
                    val inst = f.get(null)
                    if (inst != null) {
                        smInstance = inst
                        Log.i(TAG, "static field $name -> $inst")
                        return inst
                    }
                } catch (_: NoSuchFieldException) {}
            }

            // Pattern B: static getInstance(Context) factory — some firmware versions.
            try {
                val m = cls.getMethod("getInstance", android.content.Context::class.java)
                m.isAccessible = true
                // We don't have a context here, but we can pass null and hope it
                // tolerates it; if not, the catch below will fall through.
                try {
                    val inst = m.invoke(null, appContext)
                    if (inst != null) {
                        smInstance = inst
                        Log.i(TAG, "getInstance(Context) -> $inst")
                        return inst
                    }
                } catch (_: Throwable) {}
            } catch (_: NoSuchMethodException) {}

            // Pattern C: static no-arg getInstance() — some jar variants.
            try {
                val m = cls.getMethod("getInstance")
                m.isAccessible = true
                val inst = m.invoke(null)
                if (inst != null) {
                    smInstance = inst
                    Log.i(TAG, "getInstance() -> $inst")
                    return inst
                }
            } catch (_: NoSuchMethodException) {}

            // Pattern D: reflection into the interface com.hisilicon.android.tvapi.SourceManager
            // which is what SourceManagerImpl implements; sometimes the class itself
            // is not instantiable but the interface exposes the same field.
            try {
                val iface = Class.forName("com.hisilicon.android.tvapi.SourceManager")
                for (name in fieldCandidates) {
                    try {
                        val f = iface.getDeclaredField(name)
                        f.isAccessible = true
                        val inst = f.get(null)
                        if (inst != null) {
                            smInstance = inst
                            smClass = inst.javaClass
                            Log.i(TAG, "interface field $name -> $inst (class=${smClass!!.name})")
                            return inst
                        }
                    } catch (_: NoSuchFieldException) {}
                }
            } catch (_: Throwable) {}

            Log.e(TAG, "obtain() failed: no field/factory matched")
            null
        } catch (t: Throwable) {
            Log.e(TAG, "obtain() outer failure: ${t.javaClass.simpleName}: ${t.message}", t)
            null
        }
    }

    private var appContext: android.content.Context? = null

    fun init(ctx: android.content.Context) {
        appContext = ctx.applicationContext ?: ctx
    }

    fun currentSourceId(): Int {
        val inst = obtain() ?: return -1
        return try {
            val cls = smClass ?: inst.javaClass
            val m = cls.getMethod("getCurSourceId")
            m.isAccessible = true
            extractInt(m.invoke(inst))
        } catch (t: Throwable) {
            Log.e(TAG, "getCurSourceId failed: ${t.javaClass.simpleName}: ${t.message}", t)
            -1
        }
    }

    fun availableSourceIds(): IntArray {
        val inst = obtain() ?: return IntArray(0)
        val cls = smClass ?: inst.javaClass
        // Try the primary method name first, then alternates we saw in the string pool.
        for (name in listOf("getAvailSourceList", "getSourceList")) {
            try {
                val m = cls.getMethod(name)
                m.isAccessible = true
                val res = m.invoke(inst)
                val parsed = parseIds(res)
                Log.i(TAG, "$name() -> ${describe(res)} parsed=${parsed.toList()}")
                if (parsed.isNotEmpty()) return parsed
            } catch (_: NoSuchMethodException) {}
            // Try the int[] out-parameter variant
            try {
                val m = cls.getMethod(name, IntArray::class.java)
                m.isAccessible = true
                val out = IntArray(64)
                val res = m.invoke(inst, out)
                val count = extractInt(res)
                if (count in 1..out.size) {
                    val slice = out.copyOf(count)
                    Log.i(TAG, "$name(int[]) -> ret=$res out[0..$count]=${slice.toList()}")
                    return slice
                }
                val trimmed = out.takeWhile { it != 0 }
                if (trimmed.isNotEmpty()) {
                    Log.i(TAG, "$name(int[]) -> trimmed=${trimmed}")
                    return trimmed.toIntArray()
                }
            } catch (_: NoSuchMethodException) {}
        }
        Log.w(TAG, "no source-list method returned a non-empty result")
        IntArray(0)
    }

    fun selectSource(sourceId: Int): Boolean {
        val inst = obtain() ?: return false
        val cls = smClass ?: inst.javaClass
        for (name in listOf("selectSource", "setSource", "setCurSourceId", "switchSource")) {
            try {
                val m = cls.getMethod(name, Int::class.javaPrimitiveType)
                m.isAccessible = true
                val ret = m.invoke(inst, sourceId)
                val code = extractInt(ret)
                Log.i(TAG, "$name($sourceId) -> ${describe(ret)} (code=$code)")
                return code == 0 || ret == null
            } catch (_: NoSuchMethodException) {}
        }
        Log.e(TAG, "no setter method matched for $sourceId")
        return false
    }

    private fun describe(v: Any?): String = when (v) {
        null -> "null"
        is IntArray -> "IntArray[${v.size}]=${v.take(16)}"
        is Array<*> -> "Array[${v.size}]=${v.take(16)}"
        is Collection<*> -> "${v.javaClass.simpleName}[${v.size}]=${v.take(16)}"
        else -> "${v.javaClass.simpleName}($v)"
    }

    private fun parseIds(res: Any?): IntArray = when (res) {
        null -> IntArray(0)
        is IntArray -> res.filter { it != 0 }.toIntArray()
        is Array<*> -> res.mapNotNull { (it as? Number)?.toInt() }.filter { it != 0 }.toIntArray()
        is Collection<*> -> res.mapNotNull { (it as? Number)?.toInt() }.filter { it != 0 }.toIntArray()
        is Int -> if (res != 0) intArrayOf(res) else IntArray(0)
        else -> IntArray(0)
    }

    private fun extractInt(ret: Any?): Int = when (ret) {
        null -> 0
        is Int -> ret
        is IntArray -> if (ret.isNotEmpty()) ret[0] else 0
        is Array<*> -> (ret.firstOrNull() as? Int) ?: 0
        else -> 0
    }
}