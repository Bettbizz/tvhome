package app.tvhome.launcher

import android.util.Log

object SourceSwitcher {

    private const val TAG = "TVHOME-SRC"
    private const val IMPL = "com.hisilicon.android.tvapi.impl.SourceManagerImpl"

    private var appContext: android.content.Context? = null
    private var smInstance: Any? = null
    private var smClass: Class<*>? = null

    fun init(ctx: android.content.Context) {
        appContext = ctx.applicationContext ?: ctx
    }

    // ---------------------------------------------------------------
    // Obtain the singleton. Logs every field and every method it sees,
    // then tries every static field whose value is an instance of the
    // class, then every static factory, then the no-arg constructor.
    // ---------------------------------------------------------------
    private fun obtain(): Any? {
        if (smInstance != null) return smInstance

        val cls: Class<*>
        try {
            cls = Class.forName(IMPL)
            Log.i(TAG, "Class.forName($IMPL) OK -> $cls")
        } catch (t: Throwable) {
            Log.e(TAG, "ClassNotFoundException: $IMPL (${t.message})", t)
            return null
        }
        smClass = cls

        Log.i(TAG, "--- Declared fields of SourceManagerImpl ---")
        for (f in cls.declaredFields) {
            Log.i(TAG, "  ${java.lang.reflect.Modifier.toString(f.modifiers)} ${f.type.name} ${f.name}")
        }

        Log.i(TAG, "--- Declared methods of SourceManagerImpl ---")
        for (m in cls.declaredMethods) {
            val params = m.parameterTypes.joinToString(",") { it.simpleName }
            Log.i(TAG, "  ${m.returnType.simpleName} ${m.name}($params)")
        }

        // Static fields whose value is assignable to the class
        for (f in cls.declaredFields) {
            try {
                if (!java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                if (!cls.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                val v = f.get(null)
                if (v != null) {
                    smInstance = v
                    Log.i(TAG, "Static field ${f.name} -> $v")
                    return v
                }
            } catch (t: Throwable) {
                Log.w(TAG, "field ${f.name} threw: ${t.message}")
            }
        }

        // Static factory methods whose return type is assignable to the class
        for (m in cls.declaredMethods) {
            try {
                if (!java.lang.reflect.Modifier.isStatic(m.modifiers)) continue
                if (!cls.isAssignableFrom(m.returnType)) continue
                val params = m.parameterTypes
                m.isAccessible = true
                val v: Any? = when {
                    params.isEmpty() -> m.invoke(null)
                    params.size == 1 && params[0] == android.content.Context::class.java ->
                        m.invoke(null, appContext)
                    else -> null
                }
                if (v != null) {
                    smInstance = v
                    Log.i(TAG, "Static factory ${m.name}(${params.joinToString(",") { it.simpleName }}) -> $v")
                    return v
                }
            } catch (t: Throwable) {
                Log.w(TAG, "factory ${m.name} threw: ${t.message}")
            }
        }

        // Fall back to no-arg constructor (some firmware versions allow it)
        try {
            val ctor = cls.getDeclaredConstructor()
            ctor.isAccessible = true
            val v = ctor.newInstance()
            smInstance = v
            Log.i(TAG, "new SourceManagerImpl() -> $v")
            return v
        } catch (t: Throwable) {
            Log.w(TAG, "no-arg constructor threw: ${t.message}")
        }

        Log.e(TAG, "obtain() failed: no field/factory matched")
        return null
    }

    // ---------------------------------------------------------------
    // Return the current source ID (or -1 on failure).
    // ---------------------------------------------------------------
    fun currentSourceId(): Int {
        val inst = obtain() ?: return -1
        val cls = smClass ?: inst.javaClass
        for (name in listOf("getCurSourceId", "getCurrentSourceId", "getSelectSourceId")) {
            try {
                val m = cls.getMethod(name)
                m.isAccessible = true
                val ret = m.invoke(inst)
                val v = extractInt(ret)
                Log.i(TAG, "$name() -> $ret (int=$v)")
                return v
            } catch (_: NoSuchMethodException) {
            } catch (t: Throwable) {
                Log.w(TAG, "$name() threw: ${t.message}")
            }
        }
        Log.e(TAG, "no current-source getter matched")
        return -1
    }

    // ---------------------------------------------------------------
    // Return the list of selectable source IDs, or an empty array.
    // Tries multiple method signatures: no-arg, int[] out, int[]+int.
    // ---------------------------------------------------------------
    fun availableSourceIds(): IntArray {
        val inst = obtain() ?: return IntArray(0)
        val cls = smClass ?: inst.javaClass

        for (name in listOf("getAvailSourceList", "getSourceList", "getAvailableSourceList")) {
            // Variant 1: no-arg
            try {
                val m = cls.getMethod(name)
                m.isAccessible = true
                val res = m.invoke(inst)
                val parsed = parseIds(res)
                Log.i(TAG, "$name() -> ${describe(res)} parsed=${parsed.toList()}")
                if (parsed.isNotEmpty()) return parsed
            } catch (_: NoSuchMethodException) {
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
            } catch (t: Throwable) {
                Log.w(TAG, "$name(int[]) threw: ${t.message}")
            }

            // Variant 3: int[] + int size
            try {
                val m = cls.getMethod(name, IntArray::class.java, Int::class.javaPrimitiveType)
                m.isAccessible = true
                val out = IntArray(64)
                val res = m.invoke(inst, out, 64)
                val count = extractInt(res)
                if (count in 1..out.size) {
                    val slice = out.copyOf(count)
                    Log.i(TAG, "$name(int[],int) -> count=$count list=${slice.toList()}")
                    return slice
                }
            } catch (_: NoSuchMethodException) {
            } catch (t: Throwable) {
                Log.w(TAG, "$name(int[],int) threw: ${t.message}")
            }
        }

        Log.w(TAG, "no source-list method returned a non-empty result")
        return IntArray(0)
    }

    // ---------------------------------------------------------------
    // Switch to a source ID.
    // ---------------------------------------------------------------
    fun selectSource(sourceId: Int): Boolean {
        val inst = obtain() ?: return false
        val cls = smClass ?: inst.javaClass

        for (name in listOf("selectSource", "setSource", "setCurSourceId", "switchSource", "onSelectSource")) {
            try {
                val m = cls.getMethod(name, Int::class.javaPrimitiveType)
                m.isAccessible = true
                val ret = m.invoke(inst, sourceId)
                val code = extractInt(ret)
                Log.i(TAG, "$name($sourceId) -> ${describe(ret)} (code=$code)")
                return code == 0 || ret == null
            } catch (_: NoSuchMethodException) {
            } catch (t: Throwable) {
                Log.w(TAG, "$name($sourceId) threw: ${t.javaClass.simpleName}: ${t.message}")
            }
        }

        Log.e(TAG, "no setter method matched for $sourceId")
        return false
    }

    // ---------------------------------------------------------------
    // Utilities
    // ---------------------------------------------------------------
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