package app.tvhome.launcher

import android.util.Log
import java.lang.reflect.Method

/**
 * Reflection bridge into the vendor HiSilicon TV API
 * com.hisilicon.android.tvapi.impl.SourceManagerImpl.
 *
 * The library (HitvShare.jar) is declared as <uses-library> in AndroidManifest,
 * so once that is present Class.forName works and every call below succeeds.
 *
 * Confirmed names (from HitvShare.jar string pool):
 *   - Impl class : com.hisilicon.android.tvapi.impl.SourceManagerImpl
 *   - Interface  : com.hisilicon.android.tvapi.SourceManager
 *   - Singleton  : sourceManagerImplinstance + getInstance()
 *   - Methods    : getCurSourceId(), getAvailSourceList(), selectSource(int)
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
            val m: Method = cls.getMethod("getInstance")
            m.isAccessible = true
            val inst = m.invoke(null)
            smInstance = inst
            Log.i(TAG, "SourceManagerImpl.getInstance() ok: $inst")
            inst
        } catch (t: Throwable) {
            Log.e(TAG, "could not obtain SourceManagerImpl: ${t.javaClass.simpleName}: ${t.message}", t)
            null
        }
    }

    fun currentSourceId(): Int {
        val inst = obtain() ?: return -1
        return try {
            val m = smClass!!.getMethod("getCurSourceId")
            m.isAccessible = true
            extractInt(m.invoke(inst))
        } catch (t: Throwable) {
            Log.e(TAG, "getCurSourceId failed: ${t.message}", t)
            -1
        }
    }

    fun availableSourceIds(): IntArray {
        val inst = obtain() ?: return IntArray(0)
        return try {
            val m = smClass!!.getMethod("getAvailSourceList")
            m.isAccessible = true
            when (val res = m.invoke(inst)) {
                is IntArray -> res
                is Array<*> -> res.filterIsInstance<Int>().toIntArray()
                else -> IntArray(0)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "getAvailSourceList failed: ${t.message}", t)
            IntArray(0)
        }
    }

    fun selectSource(sourceId: Int): Boolean {
        val inst = obtain() ?: return false
        return try {
            val m = smClass!!.getMethod("selectSource", Int::class.javaPrimitiveType)
            m.isAccessible = true
            val ret = m.invoke(inst, sourceId)
            val code = extractInt(ret)
            Log.i(TAG, "selectSource($sourceId) -> $ret (code=$code)")
            code == 0 || ret == null
        } catch (t: Throwable) {
            Log.e(TAG, "selectSource($sourceId) failed: ${t.javaClass.simpleName}: ${t.message}", t)
            false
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