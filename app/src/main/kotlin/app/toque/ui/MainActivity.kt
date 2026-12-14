package app.toque.ui

import android.app.Activity
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.toque.Prefs
import app.toque.ToqueApp
import app.toque.core.i18n.I18n
import app.toque.core.i18n.tr
import app.toque.core.machine.EventType
import app.toque.core.machine.JobSpec
import app.toque.core.machine.MachineEvent
import app.toque.core.machine.PauseReason
import app.toque.core.machine.Programs
import app.toque.core.machine.SafetyPolicy
import app.toque.core.machine.Snapshot
import app.toque.core.machine.Verdict
import app.toque.core.recipes.Recipe
import app.toque.recipes.HomeServer
import app.toque.recipes.LidlSync
import app.toque.recipes.SyncService
import app.toque.ui.screens.CookScreen
import app.toque.ui.screens.HomeScreen
import app.toque.ui.screens.RecipeScreen
import app.toque.ui.screens.KnobSetupScreen
import app.toque.ui.screens.SettingsScreen
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Écran d'accueil du robot (lanceur) : une seule activité, des écrans empilés. */
class MainActivity : Activity() {
    lateinit var app: ToqueApp
        private set
    private lateinit var root: FrameLayout
    private lateinit var content: FrameLayout
    private lateinit var overlay: FrameLayout
    private lateinit var topBar: TopBar
    private lateinit var machineBar: MachineBar
    private val stack = ArrayList<Screen>()
    private val main = Handler(Looper.getMainLooper())
    private var unsubscribe: (() -> Unit)? = null
    private var unsubscribeEvents: (() -> Unit)? = null
    private var tone: ToneGenerator? = null
    private var player: MediaPlayer? = null
    private var toastView: TextView? = null
    private var lastKnobMs = 0L
    private lateinit var standby: Standby
    private var swallowTouch = false
    /** Rattrape les appuis tombés juste à côté d'un bouton (bords de l'écran surtout). */
    private val touchAssist = TouchAssist { window?.decorView }
    fun touchRescued(): Int = touchAssist.rescued
    var knobListener: ((KeyEvent) -> Unit)? = null

    val prefs: Prefs get() = app.prefs
    val machine get() = app.machine
    val snapshot: Snapshot get() = app.machine.snapshot

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = ToqueApp.of(this)
        val dm = resources.displayMetrics
        Ui.init(dm.widthPixels, dm.heightPixels)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawable(Ui.background())

        root = FrameLayout(this)
        root.background = Ui.background()
        val column = Ui.vertical(this)
        topBar = TopBar(this)
        column.addView(topBar, Ui.lp(Ui.MATCH, Ui.u(60)))
        content = FrameLayout(this)
        column.addView(content, Ui.lp(Ui.MATCH, 0, 1f))
        machineBar = MachineBar(this)
        column.addView(machineBar, Ui.lp(Ui.MATCH, Ui.WRAP))
        root.addView(column, Ui.flp())
        overlay = FrameLayout(this)
        overlay.visibility = View.GONE
        root.addView(overlay, Ui.flp())
        setContentView(root)
        standby = Standby(this, root)

        try {
            tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
        } catch (_: RuntimeException) {
        }

        app.machine.connect()
        app.recipes.load()
        SyncService.schedule(this)
        push(HomeScreen(this))
        if (reopenSettings) {
            reopenSettings = false
            push(SettingsScreen(this))
        } else if (!prefs.knobReady && !prefs.knobSetupShown) {
            // Premier lancement : le bouton du robot n'envoie pas les mêmes touches partout.
            prefs.knobSetupShown = true
            push(KnobSetupScreen(this))
        }
    }

    /** Applique la langue choisie dans les réglages : l'interface est reconstruite, on revient aux réglages. */
    fun applyLanguage() {
        I18n.select(I18n.resolve(prefs.language, Locale.getDefault().language).code)
        reopenSettings = true
        recreate()
    }

    override fun onStart() {
        super.onStart()
        unsubscribe = app.machine.onSnapshot { s ->
            topBar.update(s)
            machineBar.update(s)
            stack.lastOrNull()?.onSnapshot(s)
            standby.onSnapshot(s)
        }
        unsubscribeEvents = app.machine.onEvent { e -> onMachineEvent(e) }
        topBar.startClock()
        standby.start()
        unsubscribeHome = app.home.onChange { openSent() }
        // Écran d'ambiance en veille quand quelqu'un est dans la cuisine (serveur maison).
        unsubscribeAmbient = app.home.onAmbient { standby.setAmbient(it) }
        standby.setAmbient(app.home.ambient)
        openSent()
    }

    private var unsubscribeHome: (() -> Unit)? = null
    private var unsubscribeAmbient: (() -> Unit)? = null

    /**
     * Recette envoyée depuis le téléphone : ouverte ici, prête à lancer (rien ne démarre tout seul).
     * Pendant une cuisson, elle attend la fin (elle est relue toutes les 20 s).
     */
    private fun openSent() {
        val s = app.home.sent ?: return
        if (s.at <= prefs.lastSentAt) return
        if (snapshot.busy || current is CookScreen) return
        prefs.lastSentAt = s.at
        app.home.ackSent(s.at)
        val r = app.recipes.get(s.id) ?: return
        standby.leaveAmbient()
        push(RecipeScreen(this, r, initialServings = s.servings))
        toast(tr("Recette envoyée depuis le téléphone"), Ui.OK)
    }

    /** Tableau de bord de la maison, depuis l'accueil (seulement avec un serveur maison réglé). */
    fun showDashboard() = standby.showDashboard()

    fun hasDashboard(): Boolean = HomeServer.configured(prefs)

    /** Recette touchée sur l'écran d'ambiance : on revient au robot, recette ouverte (rien ne démarre). */
    fun openFromAmbient(r: Recipe) {
        standby.leaveAmbient()
        if (snapshot.busy || current is CookScreen) return
        push(RecipeScreen(this, r))
    }

    override fun onResume() {
        super.onResume()
        immersive()
        prefs.returnBubble = false
        ReturnBubble.stop(this)
        if (prefs.vendorSession) endVendorSession()
    }

    override fun onStop() {
        unsubscribe?.invoke()
        unsubscribeEvents?.invoke()
        unsubscribeHome?.invoke()
        unsubscribeHome = null
        unsubscribeAmbient?.invoke()
        unsubscribeAmbient = null
        topBar.stopClock()
        standby.stop()
        super.onStop()
    }

    override fun onDestroy() {
        tone?.release()
        player?.release()
        player = null
        main.removeCallbacks(timerTick)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    @Suppress("DEPRECATION")
    private fun immersive() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    // ------------------------------------------------------------------ navigation

    val current: Screen? get() = stack.lastOrNull()
    val depth: Int get() = stack.size

    fun push(s: Screen) {
        hideKeyboard()
        stack.lastOrNull()?.onHide()
        stack += s
        show(s)
    }

    /** Remplace l'écran courant (pas de retour vers lui). */
    fun replace(s: Screen) {
        hideKeyboard()
        stack.removeLastOrNull()?.onHide()
        stack += s
        show(s)
    }

    fun back() {
        if (stack.size <= 1) return
        val top = stack.last()
        if (!top.canLeave()) return
        hideKeyboard()
        top.onHide()
        stack.removeAt(stack.size - 1)
        show(stack.last())
    }

    fun home() {
        hideKeyboard()
        while (stack.size > 1) stack.removeAt(stack.size - 1).onHide()
        show(stack.first())
    }

    private fun show(s: Screen) {
        content.removeAllViews()
        val v = s.view
        (v.parent as? FrameLayout)?.removeView(v)
        content.addView(v, Ui.flp())
        topBar.setTitle(s.title, stack.size > 1)
        s.onShow()
        s.onSnapshot(snapshot)
    }

    fun refreshTitle() {
        current?.let { topBar.setTitle(it.title, stack.size > 1) }
    }

    override fun onBackPressed() {
        if (overlay.visibility == View.VISIBLE) {
            closeOverlay()
            return
        }
        back()
    }

    // ------------------------------------------------------------------ bouton rotatif

    // ------------------------------------------------------------------ veille

    /** Le geste qui réveille l'écran ne fait rien d'autre (on ne lance rien en le touchant dans le noir). */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) swallowTouch = standby.onInput()
        if (swallowTouch) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) swallowTouch = false
            return true
        }
        // Pas sur l'écran de test : il doit montrer où l'écran sent vraiment le doigt.
        if (current !is TouchTestScreen) touchAssist.adjust(event)
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && standby.onKnob()) return true
        knobListener?.let { l ->
            if (event.action == KeyEvent.ACTION_DOWN) l(event)
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && overlay.visibility != View.VISIBLE) {
            val k = event.keyCode
            // Par défaut : les flèches, et les touches du bouton du robot (clavier mtk-kpd :
            // F6 à droite, F7 à gauche, F5 à l'appui).
            val left = prefs.knobLeft.let {
                if (it >= 0) it == k else k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_F7
            }
            val right = prefs.knobRight.let {
                if (it >= 0) it == k else k == KeyEvent.KEYCODE_DPAD_RIGHT || k == KeyEvent.KEYCODE_F6
            }
            val press = prefs.knobPress.let {
                if (it >= 0) it == k else k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_F5
            }
            val s = current
            if ((left || right || press) && !prefs.knobSetupDone) prefs.knobSetupDone = true
            if (s != null) {
                // Tourner le bouton sert toujours à l'écran, même après une recherche : le champ de
                // saisie lâche le focus et le clavier se ferme. L'appui reste au champ s'il a le focus.
                val inText = currentFocus is android.widget.EditText
                if (inText && (left || right)) {
                    currentFocus?.clearFocus()
                    hideKeyboard()
                }
                if (left && s.onKnob(-1)) return true
                if (right && s.onKnob(1)) return true
                if (!inText && press && s.onKnobPress()) return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL && standby.onKnob()) return true
        if (event.action == MotionEvent.ACTION_SCROLL) {
            // Encodeur rotatif (AXIS_SCROLL) ou molette (AXIS_VSCROLL)
            val v = event.getAxisValue(AXIS_SCROLL).let { if (it == 0f) -event.getAxisValue(MotionEvent.AXIS_VSCROLL) else it }
            val now = System.currentTimeMillis()
            if (v != 0f && now - lastKnobMs > 40) {
                lastKnobMs = now
                if (!prefs.knobSetupDone) prefs.knobSetupDone = true
                if (current?.onKnob(if (v > 0) 1 else -1) == true) return true
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    // ------------------------------------------------------------------ évènements machine

    private fun onMachineEvent(e: MachineEvent) {
        val ownSound = current?.ownsFinishSound(e) == true
        current?.onEvent(e)
        if (e.type != EventType.LINK_CHANGED && e.type != EventType.PHASE_CHANGED) standby.poke()
        when (e.type) {
            // Fin d'étape : le son d'étape (Anouk), sinon le double bip ; la dernière étape d'une
            // recette joue la mélodie de fin à la place (CookScreen.ownsFinishSound).
            EventType.JOB_FINISHED -> if (!ownSound && !playStepSound()) chime(2)
            EventType.FAULT -> { chime(3); toast(e.message, Ui.DANGER) }
            EventType.LID_OPENED -> if (snapshot.busy || snapshot.state != null) toast(tr("Couvercle ouvert : pause"), Ui.WARN)
            EventType.JOB_PAUSED -> if (e.message != PauseReason.USER.label) toast(e.message, Ui.WARN)
            EventType.TURBO_END -> toast(e.message, Ui.TEXT2)
            else -> Unit
        }
    }

    /** Quantité à peser atteinte. */
    fun weighBeep() {
        if (prefs.sound) Sounds.weighReached(prefs.weighSound)
    }

    /** Fin de recette : mélodie forte, comme l'appli d'origine. */
    fun recipeDoneSound() {
        if (prefs.sound) Sounds.recipeDone()
    }

    /**
     * Son de fin d'étape : d'abord un fichier « fin-etape.* » (m4a, mp3, ogg, wav) déposé par adb dans
     * /sdcard/Android/data/app.toque/files/sons/, sinon le son intégré (assets/sons/fin-etape.m4a).
     * Aucun des deux lisible : le double bip habituel.
     */
    private fun playStepSound(): Boolean {
        if (!prefs.sound) return false
        val dir: File? = try { getExternalFilesDir("sons") } catch (_: Exception) { null }
        val custom = dir?.listFiles()?.filter { it.isFile && it.name.startsWith("fin-etape.") }?.minByOrNull { it.name }
        if (custom != null && play(custom.name) { it.setDataSource(custom.absolutePath) }) return true
        return play(STEP_SOUND_ASSET) { mp ->
            assets.openFd(STEP_SOUND_ASSET).use { fd -> mp.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length) }
        }
    }

    private fun play(name: String, source: (MediaPlayer) -> Unit): Boolean {
        player?.release()
        player = null
        return try {
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build())
            source(mp)
            mp.setOnCompletionListener { done ->
                done.release()
                if (player === done) player = null
            }
            mp.prepare()
            mp.start()
            true
        } catch (e: Exception) {
            player?.release()
            player = null
            app.log.write("son", "son de fin d'étape illisible ($name) : $e")
            false
        }
    }

    // ------------------------------------------------------------------ minuteur des étapes à la main

    /** Fin du minuteur (horloge de démarrage) ; 0 : aucun minuteur. Il continue quel que soit l'écran. */
    private var timerEndMs = 0L
    var timerLabel = ""
        private set
    private val timerTick = object : Runnable {
        override fun run() {
            if (timerEndMs == 0L) return
            if (SystemClock.elapsedRealtime() >= timerEndMs) finishTimer() else main.postDelayed(this, 1000)
        }
    }

    /** Secondes restantes, 0 sans minuteur. */
    val timerRemaining: Int
        get() = if (timerEndMs == 0L) 0 else ((timerEndMs - SystemClock.elapsedRealtime() + 999) / 1000).toInt().coerceAtLeast(0)

    fun startTimer(seconds: Int, label: String) {
        timerEndMs = SystemClock.elapsedRealtime() + seconds * 1000L
        timerLabel = label
        main.removeCallbacks(timerTick)
        main.postDelayed(timerTick, 1000)
    }

    fun stopTimer() {
        timerEndMs = 0L
        main.removeCallbacks(timerTick)
    }

    private fun finishTimer() {
        timerEndMs = 0L
        standby.poke()
        if (!playStepSound()) chime(3)
        toast(tr("Minuteur terminé : %s", timerLabel), Ui.OK)
    }

    fun chime(times: Int = 1) {
        if (!prefs.sound) return
        val t = tone ?: return
        for (i in 0 until times) main.postDelayed({
            try {
                t.startTone(if (times >= 3) ToneGenerator.TONE_PROP_NACK else ToneGenerator.TONE_PROP_ACK, 180)
            } catch (_: RuntimeException) {
            }
        }, i * 260L)
    }

    // ------------------------------------------------------------------ dialogues et messages

    fun toast(message: String, color: Int = Ui.TEXT) {
        toastView?.let { root.removeView(it) }
        val t = Ui.text(this, message, 19f, color, Ui.MEDIUM)
        t.setPadding(Ui.u(24), Ui.u(14), Ui.u(24), Ui.u(14))
        t.background = Ui.round(Ui.SURFACE3, 40f, Ui.STROKE, 1f)
        t.gravity = Gravity.CENTER
        t.maxWidth = Ui.u(820)
        val lp = Ui.flp(Ui.WRAP, Ui.WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        lp.bottomMargin = Ui.u(110)
        root.addView(t, lp)
        toastView = t
        t.alpha = 0f
        t.animate().alpha(1f).setDuration(150).start()
        main.postDelayed({
            if (toastView === t) {
                t.animate().alpha(0f).setDuration(200).withEndAction { root.removeView(t); if (toastView === t) toastView = null }.start()
            }
        }, 3_200)
    }

    fun refusal(v: Verdict) {
        if (!v.ok) toast(v.message, Ui.WARN)
    }

    /** Affiche une carte modale au centre de l'écran. */
    fun showOverlay(card: View, width: Int = 640, dismissOnScrim: Boolean = true) {
        hideKeyboard()
        overlay.removeAllViews()
        overlay.setBackgroundColor(Ui.SCRIM)
        overlay.isClickable = true
        overlay.setOnClickListener { if (dismissOnScrim) closeOverlay() }
        card.isClickable = true
        overlay.addView(card, Ui.flp(Ui.u(width), Ui.WRAP, Gravity.CENTER))
        overlay.visibility = View.VISIBLE
        overlay.alpha = 0f
        overlay.animate().alpha(1f).setDuration(120).start()
    }

    fun closeOverlay() {
        overlay.visibility = View.GONE
        overlay.removeAllViews()
    }

    /** Dialogue de confirmation. */
    fun confirm(title: String, message: String, yes: String, no: String = tr("Annuler"),
                danger: Boolean = false, icon: Icon.Kind = Icon.Kind.WARNING, onYes: () -> Unit) {
        val card = Ui.card(this, 28f, Ui.SURFACE2)
        card.setPadding(Ui.u(32), Ui.u(28), Ui.u(32), Ui.u(26))
        val head = Ui.horizontal(this)
        head.addView(Icon(this, icon, if (danger) Ui.DANGER else Ui.ACCENT), LinearLayout.LayoutParams(Ui.u(34), Ui.u(34)).apply { rightMargin = Ui.u(14) })
        head.addView(Ui.text(this, title, 26f, Ui.TEXT, Ui.MEDIUM))
        card.addView(head)
        card.addView(Ui.text(this, message, 19f, Ui.TEXT2).apply { setLineSpacing(0f, 1.2f) }, Ui.lp(t = 16, b = 26))
        val row = Ui.horizontal(this, Gravity.END or Gravity.CENTER_VERTICAL)
        row.addView(Ui.button(this, no, Ui.Style.GHOST, height = 60) { closeOverlay() })
        row.addView(Ui.spacer(this, w = 14))
        row.addView(Ui.button(this, yes, if (danger) Ui.Style.DANGER else Ui.Style.PRIMARY, height = 60) {
            closeOverlay()
            onYes()
        })
        card.addView(row)
        showOverlay(card, 680)
    }

    /**
     * Démarre un programme ; si le contenu est chaud, demande d'abord la confirmation
     * de mixage (comme l'appli d'origine, mais avant tout mouvement).
     */
    fun startJob(requested: JobSpec, onHotConfirmed: () -> Unit = {}, done: (Verdict) -> Unit = {}) {
        // Vapeur (écran Programmes, étapes de recette) : préchauffage d'abord, si le réglage le demande.
        val spec = if (prefs.steamPreheat) Programs.withSteamPreheat(requested) else requested
        machine.start(spec) { v ->
            if (!v.ok && v.has(SafetyPolicy.HOT_BLEND) && v.violations.size == 1) {
                confirm(
                    tr("Contenu chaud"),
                    tr("Le bol est à %d °C. Mixer chaud peut provoquer des projections.\n\n" +
                        "Vérifiez que le couvercle est verrouillé, que le gobelet est en place et que le bol n'est pas trop rempli.", snapshot.actualTempC) +
                        if (prefs.hotRamp) " " + tr("La vitesse montera progressivement.") else "",
                    tr("Mixer quand même"), icon = Icon.Kind.THERMO,
                ) {
                    onHotConfirmed()
                    machine.start(spec.copy(hotBlendConfirmed = true)) { v2 -> refusal(v2); done(v2) }
                }
            } else {
                refusal(v)
                done(v)
            }
        }
    }

    fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        currentFocus?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    // ------------------------------------------------------------------ appli d'origine

    /** Retour depuis l'appli d'origine : on la coupe du moteur et on reprend la main (plus d'import de recettes Lidl). */
    private fun endVendorSession() {
        prefs.vendorSession = false
        toast(tr("Reprise de la main sur le robot…"))
        Thread {
            val sync = LidlSync(this, prefs, app.recipes, app.log)
            sync.forceStop()
            sync.setVendorHardware(false)
            main.post { machine.resumePort() }
        }.start()
    }

    fun openVendorApp() {
        if (snapshot.busy) {
            toast(tr("Arrêtez d'abord le programme en cours"), Ui.WARN)
            return
        }
        confirm(
            tr("Ouvrir l'appli d'origine"),
            tr("Toque libère le moteur et lance l'appli Monsieur Cuisine d'origine, qui se synchronise avec les serveurs Lidl comme d'habitude.\n\n" +
                "Revenez ensuite à Toque avec le bouton « Retour à Toque » affiché par-dessus (vous pouvez le déplacer)."),
            tr("Ouvrir"), icon = Icon.Kind.SYNC,
        ) {
            machine.suspendPort { v ->
                if (!v.ok) { refusal(v); return@suspendPort }
                Thread {
                    // Sans bouton de retour, impossible de revenir à Toque : on n'ouvre pas.
                    if (!ReturnBubble.ensurePermission(this)) {
                        main.post {
                            toast(tr("Impossible d'afficher le bouton « Retour à Toque » (root ?) : ouverture annulée"), Ui.WARN)
                            machine.resumePort()
                        }
                        return@Thread
                    }
                    val sync = LidlSync(this, prefs, app.recipes, app.log)
                    val enabled = sync.setVendorHardware(true)
                    val launch = sync.components().launch
                    main.post {
                        if (!enabled || launch == null) {
                            toast(tr("Appli d'origine indisponible (root ?)"), Ui.WARN)
                            machine.resumePort()
                        } else {
                            prefs.vendorSession = true
                            prefs.returnBubble = true
                            ReturnBubble.start(this)
                            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                }.start()
            }
        }
    }

    /** Paramètres Android (accès caché), avec le bouton « Retour à Toque » pour en revenir. */
    fun openAndroidSettings() {
        Thread {
            val ok = ReturnBubble.ensurePermission(this)
            main.post {
                if (!ok) {
                    toast(tr("Impossible d'afficher le bouton « Retour à Toque » (root ?) : ouverture annulée"), Ui.WARN)
                    return@post
                }
                prefs.returnBubble = true
                ReturnBubble.start(this)
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                    prefs.returnBubble = false
                    ReturnBubble.stop(this)
                }
            }
        }.start()
    }

    /**
     * Appli Magisk (droits root : « Réponse automatique », autorisation de Toque), avec le bouton
     * « Retour à Toque ». Magisk peut avoir été masqué sous un autre nom : on cherche aussi par libellé.
     */
    fun openMagisk() {
        Thread {
            val launch = packageManager.getLaunchIntentForPackage("com.topjohnwu.magisk") ?: try {
                val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                packageManager.queryIntentActivities(launcher, 0).firstOrNull {
                    it.loadLabel(packageManager).toString().contains("Magisk", ignoreCase = true)
                }?.activityInfo?.let { Intent(launcher).setClassName(it.packageName, it.name) }
            } catch (_: Exception) {
                null
            }
            val ok = launch != null && ReturnBubble.ensurePermission(this)
            main.post {
                if (launch == null) {
                    toast(tr("Appli Magisk introuvable sur ce robot"), Ui.WARN)
                    return@post
                }
                if (!ok) {
                    toast(tr("Impossible d'afficher le bouton « Retour à Toque » (root ?) : ouverture annulée"), Ui.WARN)
                    return@post
                }
                prefs.returnBubble = true
                ReturnBubble.start(this)
                try {
                    startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                    prefs.returnBubble = false
                    ReturnBubble.stop(this)
                    toast(tr("Appli Magisk introuvable sur ce robot"), Ui.WARN)
                }
            }
        }.start()
    }

    companion object {
        private var reopenSettings = false

        /** MotionEvent.AXIS_SCROLL (API 26), valeur fixe pour Android 6. */
        private const val AXIS_SCROLL = 26
        /** Son de fin d'étape intégré à l'appli. */
        private const val STEP_SOUND_ASSET = "sons/fin-etape.m4a"
        private val clockFormat = SimpleDateFormat("HH:mm", Locale.FRANCE)

        /** Heure affichée ; le fuseau peut changer en cours de route (réglage automatique). */
        fun now(): String {
            clockFormat.timeZone = java.util.TimeZone.getDefault()
            return clockFormat.format(Date())
        }
    }
}
