package sk.brock.nahravac.hudba

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** Jediná obrazovka: stav, vypínače, adresa feedu a denník. */
class MainActivity : Activity() {
    private lateinit var store: Store
    private lateinit var status: TextView
    private lateinit var journal: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 2_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        column.setPadding(pad, pad, pad, pad)

        status = TextView(this)
        status.textSize = 16f
        column.addView(status)
        column.addView(drySwitch())

        val auto = Switch(this)
        auto.text = "Automatika (sám pozerá feed)"
        auto.isChecked = store.auto
        auto.setOnCheckedChangeListener { _, on ->
            store.auto = on
            refresh()
        }
        column.addView(auto)

        val feed = EditText(this)
        feed.hint = "Adresa feedu (https://...)"
        feed.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        feed.setText(store.feedUrl)
        column.addView(feed)
        column.addView(button("Uložiť adresu") {
            store.feedUrl = feed.text.toString()
            toast("Uložené")
        })
        column.addView(button("Nastavenia dostupnosti") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        column.addView(button("Čo je na rade") { submit(Command.Plan) })
        column.addView(button("Spustiť teraz") { submit(Command.Now) })
        column.addView(button("Stop") { HudbaAccessibilityService.instance?.stopRequested = true })

        journal = TextView(this)
        journal.textSize = 12f
        journal.setTextIsSelectable(true)
        column.addView(journal)

        val scroll = ScrollView(this)
        scroll.addView(column)
        setContentView(scroll)
    }

    private fun drySwitch(): Switch {
        val dry = Switch(this)
        dry.text = "Skúšobný režim (nič neposiela)"
        dry.isChecked = store.appDry
        dry.setOnCheckedChangeListener { _, on ->
            if (on) {
                store.appDry = true
                refresh()
            } else if (store.appDry) {
                AlertDialog.Builder(this)
                    .setMessage("Vypnúť skúšobný režim? Appka potom videá naozaj zverejní.")
                    .setPositiveButton("Vypnúť") { _, _ ->
                        store.appDry = false
                        refresh()
                    }
                    .setNegativeButton("Nechať zapnutý") { _, _ -> dry.isChecked = true }
                    .setOnCancelListener { dry.isChecked = true }
                    .show()
            }
        }
        return dry
    }

    private fun button(label: String, action: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.setOnClickListener { action() }
        return b
    }

    private fun submit(command: Command) {
        val service = HudbaAccessibilityService.instance
        if (service == null || !service.submit(command)) toast("Najprv zapnite službu v nastaveniach dostupnosti")
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun refresh() {
        val on = HudbaAccessibilityService.instance != null
        status.text = "Verzia ${BuildConfig.VERSION_NAME}\n" +
            (if (on) "Služba dostupnosti: zapnutá" else "Služba dostupnosti: VYPNUTÁ") + "\n" +
            (if (store.appDry) "SKÚŠKA: nič sa neposiela" else "OSTRÝ režim (feed môže mať stále skúšku)")
        journal.text = RunLog.tail(this)
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresher)
    }

    override fun onPause() {
        handler.removeCallbacks(refresher)
        super.onPause()
    }
}
