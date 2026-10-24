package app.tvhome.launcher

import android.util.Log

/**
 * Reflection bridge to the vendor HiSilicon TV API.
 *
 * Confirmed from HitvShare.jar / classes.dex string pool:
 *   - Impl class  : com.hisilicon.android.tvapi.impl.SourceManagerImpl
 *   - Singleton   : static field "sourceManagerImplinstance"  (getInstance() does NOT exist)
 *   - Methods     : getCurSourceId(), getAvailSourceList(), selectSource(int)
 *
 * The class is loaded on this firmware because AndroidManifest.xml declares
 * <uses-library android:name="com.hisilicon.android.tvapi" ...>.
 */
object SourceSwitcher {

    private const val TAG = "TVHOME-SRC"
    private const val IMPL = "com.hisilicon.android.tvapi.impl.SourceManagerImpl"

    private var appContext: android.content.Context? = null
    private var smInstance: Any? = null
    private var smClass: Class<*>? = null

    fun init(ctx: android.content.Context) {
        appContext = ctx.applicationContext ?: ctx
    }

    private fun obtain(): Any? {
        if (smInstance != null) return smInstance

        val cls: Class<*>
        try {
            cls = Class.forName(IMPL)
        } catch (t: Throwable) {
            Log.e(TAG, "ClassNotFoundException: $IMPL (${t.message})", t)
            return null
        }
        smClass = cls

        // Pattern A: static field "sourceManagerImplinstance" (this is the one on this TV)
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
            } catch (_: NoSuchFieldException) {
                // try next field name
            } catch (t: Throwable) {
                Log.w(TAG, "field $name threw: ${t.message}")
            }
        }

        // Pattern B: static getInstance(Context)
        try {
            val m = cls.getMethod("getInstance", android.content.Context::class.java)
            m.isAccessible = true
            val inst = m.invoke(null, appContext)
            if (inst != null) {
                smInstance = inst
                Log.i(TAG, "getInstance(Context) -> $inst")
                return inst
            }
        } catch (_: NoSuchMethodException) {
            // method not present
        } catch (t: Throwable) {
            Log.w(TAG, "getInstance(Context) threw: ${t.message}")
        }

        // Pattern C: static getInstance()
        try {
            val m = cls.getMethod("getInstance")
            m.isAccessible = true
            val inst = m.invoke(null)
            if (inst != null) {
                smInstance = inst
                Log.i(TAG, "getInstance() -> $inst")
                return inst
            }
        } catch (_: NoSuchMethodException) {
            // method not present
        } catch (t: Throwable) {
            Log.w(TAG, "getInstance() threw: ${t.message}")
        }

        // Pattern D: interface com.hisilicon.android.tvapi.SourceManager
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
                } catch (_: NoSuchFieldException) {
                    // try next
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "interface lookup failed: ${t.message}")
        }

        Log.e(TAG, "obtain() failed: no field/factory matched")
        return null
    }

    fun currentSourceId(): Int {
        val inst = obtain() ?: return -1
        val cls = smClass ?: inst.javaClass
        return try {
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

        for (name in listOf("getAvailSourceList", "getSourceList")) {
            // Variant 1: no-arg, returns IntArray / Array / Collection
            try {
                val m = cls.getMethod(name)
                m.isAccessible = true
                val res = m.invoke(inst)
                val parsed = parseIds(res)
                Log.i(TAG, "$name() -> ${describe(res)} parsed=${parsed.toList()}")
                if (parsed.isNotEmpty()) return parsed
            } catch (_: NoSuchMethodException) {
                // try next variant
            } catch (t: Throwable) {
                Log.w(TAG, "$name() threw: ${t.message}")
            }

            // Variant 2: int[] out-parameter
            try {
                val m = cls.getMethod(name, IntArray::class.java)
                m.isAccessible = true
                val out = IntArray(64)
                val res = m.invoke(inst, out)
                val count = extractInt(res)
                if (count in 1..out.size) {
                    val slice = out.copyOf(count)
                    Log.i(TAG, "$name(int[]) -> count=$count list=${slice.toList()}")
                    return slice
                }
                val trimmed = out.takeWhile { it != 0 }
                if (trimmed.isNotEmpty()) {
                    Log.i(TAG, "$name(int[]) -> trimmed=${trimmed}")
                    return trimmed.toIntArray()
                }
            } catch (_: NoSuchMethodException) {
                // try next variant
            } catch (t: Throwable) {
                Log.w(TAG, "$name(int[]) threw: ${t.message}")
            }
        }

        Log.w(TAG, "no source-list method returned a non-empty result")
        return IntArray(0)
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
            } catch (_: NoSuchMethodException) {
                // try next name
            } catch (t: Throwable) {
                Log.w(TAG, "$name($sourceId) threw: ${t.javaClass.simpleName}: ${t.message}")
            }
        }

        Log.e(TAG, "no setter method matched for $sourceId")
        return false
    }

    private fun describe(v: Any?): String {
        return when (v) {
            null -> "null"
            is IntArray -> "IntArray[${v.size}]=${v.take(16)}"
            is Array<*> -> "Array[${v.size}]=${v.take(16)}"
            is Collection<*> -> "${v.javaClass.simpleName}[${v.size}]=${v.take(16)}"
            else -> "${v.javaClass.simpleName}($v)"
        }
    }

    private fun parseIds(res: Any?): IntArray {
        return when (res) {
            null -> IntArray(0)
            is IntArray -> res.filter { it != 0 }.toIntArray()
            is Array<*> -> res.mapNotNull { (it as? Number)?.toInt() }
                .filter { it != 0 }.toIntArray()
            is Collection<*> -> res.mapNotNull { (it as? Number)?.toInt() }
                .filter { it != 0 }.toIntArray()
            is Int -> if (res != 0) intArrayOf(res) else IntArray(0)
            else -> IntArray(0)
        }
    }

    private fun extractInt(ret: Any?): Int {
        return when (ret) {
            null -> 0
            is Int -> ret
            is IntArray -> if (ret.isNotEmpty()) ret[0] else 0
            is Array<*> -> (ret.firstOrNull() as? Int) ?: 0
            else -> 0
        }
    }
}