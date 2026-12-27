package sk.brock.nahravac.hudba

import android.content.Context
import android.content.SharedPreferences
import sk.brock.nahravac.hudba.logic.History

/** Nastavenia a pamäť odoslaného. Zápisy proti dvojitému odoslaniu idú cez commit(). */
class Store(ctx: Context) : History {
    private val p: SharedPreferences = ctx.applicationContext.getSharedPreferences("hudba", Context.MODE_PRIVATE)

    /** Skúšobný režim je po inštalácii zapnutý. */
    var appDry: Boolean
        get() = p.getBoolean("dry", true)
        set(v) {
            p.edit().putBoolean("dry", v).commit()
        }

    var auto: Boolean
        get() = p.getBoolean("auto", false)
        set(v) {
            p.edit().putBoolean("auto", v).commit()
        }

    var feedUrl: String
        get() = p.getString("feed", "").orEmpty()
        set(v) {
            p.edit().putString("feed", v.trim()).commit()
        }

    override fun isDone(key: String): Boolean = p.getBoolean("done:$key", false)

    fun markDone(key: String): Boolean = p.edit().putBoolean("done:$key", true).commit()

    override fun tries(key: String): Int = p.getInt("tries:$key", 0)

    fun addTry(key: String) {
        p.edit().putInt("tries:$key", tries(key) + 1).commit()
    }

    fun uiTries(key: String): Int = p.getInt("ui:$key", 0)

    fun addUiTry(key: String) {
        p.edit().putInt("ui:$key", uiTries(key) + 1).commit()
    }

    fun misses(bookKey: String): Int = p.getInt("miss:$bookKey", 0)

    fun miss(bookKey: String) {
        p.edit().putInt("miss:$bookKey", misses(bookKey) + 1).apply()
    }

    fun found(bookKey: String) {
        p.edit().remove("miss:$bookKey").apply()
    }

    override fun lastRunMs(): Long = p.getLong("lastRun", 0L)

    fun setLastRun(ms: Long) {
        p.edit().putLong("lastRun", ms).commit()
    }

    override fun lastDay(accountKey: String, dry: Boolean): String? = p.getString("day:$accountKey:$dry", null)

    fun setLastDay(accountKey: String, dry: Boolean, day: String) {
        p.edit().putString("day:$accountKey:$dry", day).commit()
    }
}
