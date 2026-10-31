package app.tvhome.launcher

/**
 * Picture and sound settings through the TV's own interface (HitvManager in /system/framework/HitvShare.jar),
 * the same calls the TV's settings app makes. Called by reflection, since the library is only on the TV.
 * Runs inside the launcher when the firmware allows it, otherwise as the system user through adb:
 *   CLASSPATH=/system/framework/HitvShare.jar:<this apk> app_process /system/bin app.tvhome.launcher.TvCtl <command>
 *
 * Commands (output is one line):
 *   get                       -> sound=0 picture=0 eq=50,50,50,50,50 brightness=50 contrast=50 saturation=50 sharpness=50 backlight=100
 *   sound <0-5>               Standard, News, Music, Movie, Sports, User
 *   picture <0-3>             Standard, Dynamic, Soft, User
 *   eq <band 0-4> <value>     120 Hz, 500 Hz, 1.5 kHz, 5 kHz, 10 kHz (effect parameters 3-7)
 *   pic <name> <value>        brightness, contrast, saturation, sharpness, backlight
 */
object TvCtl {
    val pictureSettings = listOf("brightness", "contrast", "saturation", "sharpness", "backlight")

    private fun manager(): Any =
        Class.forName("com.hisilicon.android.tvapi.HitvManager").getMethod("getInstance").invoke(null)!!

    private fun part(name: String): Any {
        val m = manager()
        return m.javaClass.getMethod(name).invoke(m)!!
    }

    private fun call(target: Any, method: String, vararg args: Int): Int {
        val m = target.javaClass.methods.first { it.name == method && it.parameterTypes.size == args.size }
        val result = m.invoke(target, *args.toTypedArray())
        return (result as? Int) ?: 0
    }

    private fun cap(s: String) = s.replaceFirstChar { it.uppercase() }

    fun run(args: List<String>): String {
        val audio by lazy { part("getAudio") }
        val picture by lazy { part("getPicture") }
        return when (args.firstOrNull()) {
            "get" -> {
                val eq = (3..7).joinToString(",") { call(audio, "getEffectParameter", it).toString() }
                val pics = pictureSettings.joinToString(" ") { "$it=${call(picture, "get${cap(it)}")}" }
                "sound=${call(audio, "getSoundMode")} picture=${call(picture, "getPictureMode")} eq=$eq $pics"
            }
            "sound" -> "ok ${call(audio, "setSoundMode", args[1].toInt())}"
            // the panel's light on or off (SoftOff)
            "backlight" -> "ok ${picture.javaClass.methods.first { it.name == "enableBacklight" }.invoke(picture, args[1] == "1")}"
            "picture" -> "ok ${call(picture, "setPictureMode", args[1].toInt())}"
            "eq" -> "ok ${call(audio, "setEffectParameter", 3 + args[1].toInt(), args[2].toInt())}"
            "pic" -> {
                require(args[1] in pictureSettings)
                "ok ${call(picture, "set${cap(args[1])}", args[2].toInt())}"
            }
            // Remote key presses (KEYCODE_DPAD_DOWN ...), injected directly: "input keyevent" starts a new Java VM
            // for every call (around a second on this TV), this answers in milliseconds
            "key" -> {
                val im = Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)
                val inject = im.javaClass.getMethod(
                    "injectInputEvent", android.view.InputEvent::class.java, Int::class.javaPrimitiveType
                )
                for (name in args.drop(1)) {
                    val code = android.view.KeyEvent.keyCodeFromString(name)
                    val t = android.os.SystemClock.uptimeMillis()
                    for (action in listOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) {
                        val ev = android.view.KeyEvent(
                            t, t, action, code, 0, 0, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                            android.view.InputDevice.SOURCE_KEYBOARD
                        )
                        inject.invoke(im, ev, 0)
                    }
                    Thread.sleep(60)
                }
                "ok"
            }
            else -> "error unknown command"
        }
    }

    private fun runSafely(args: List<String>): String = try {
        run(args)
    } catch (t: Throwable) {
        "error ${t.javaClass.simpleName}: ${t.message}"
    }

    /**
     * "serve": stay running and answer one command per input line (starting a Java VM on this TV takes ~20 s,
     * so the launcher starts this once and keeps it). Anything else: run one command and exit.
     */
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.firstOrNull() == "serve") {
            println("ready")
            System.out.flush()
            while (true) {
                val line = readLine() ?: break
                val cmd = line.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (cmd.isEmpty()) continue
                if (cmd[0] == "quit") break
                println(runSafely(cmd))
                System.out.flush()
            }
            return
        }
        println(runSafely(args.toList()))
    }
}
