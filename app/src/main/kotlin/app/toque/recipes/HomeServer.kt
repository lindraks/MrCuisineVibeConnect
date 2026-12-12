package app.toque.recipes

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import app.toque.Logbook
import app.toque.Prefs
import app.toque.core.i18n.tr
import app.toque.core.json.Json
import app.toque.core.json.bool
import app.toque.core.json.int
import app.toque.core.json.list
import app.toque.core.json.obj
import app.toque.core.json.str
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Serveur maison (add-on Home Assistant « Toque », sur le réseau local) : catalogue de recettes,
 * favoris et liste « À cuisiner » communs avec le téléphone, liste de courses.
 * Le robot ne fait que lire et écrire ces listes : rien ne démarre le moteur à distance.
 */
object HomeServer {
    const val DEFAULT_PORT = 8793

    /** « 192.168.1.20 » → « http://192.168.1.20:8793 » ; null si vide. */
    fun baseUrl(address: String): String? {
        var a = address.trim().trimEnd('/')
        if (a.isEmpty()) return null
        if (!a.startsWith("http://") && !a.startsWith("https://")) a = "http://$a"
        val host = a.substringAfter("://")
        if (!host.contains(':')) a = "$a:$DEFAULT_PORT"
        return a
    }

    fun configured(prefs: Prefs): Boolean = baseUrl(prefs.homeServer) != null

    /** Requête JSON ; renvoie le corps de la réponse. */
    fun call(prefs: Prefs, method: String, path: String, body: String? = null, timeoutMs: Int = 10_000,
             maxBytes: Int = 4 * 1024 * 1024): String {
        val base = baseUrl(prefs.homeServer) ?: throw IOException(tr("Serveur maison non réglé"))
        val c = URL(base + path).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs * 3
            c.requestMethod = method
            c.setRequestProperty("Accept", "application/json")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            if (code !in 200..299) throw IOException(tr("réponse %d du serveur", code))
            c.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes) throw IOException(tr("réponse trop grande"))
                }
                return String(out.toByteArray(), Charsets.UTF_8)
            }
        } finally {
            c.disconnect()
        }
    }

    fun path(id: String): String = URLEncoder.encode(id, "UTF-8").replace("+", "%20")
}

/**
 * Favoris et « À cuisiner » partagés : relus sur le serveur maison toutes les minutes ; un
 * changement fait sur le robot part tout de suite (et est réessayé tant que le serveur ne l'a pas reçu).
 */
class HomeLink(private val prefs: Prefs, private val repo: RecipeRepo, private val log: Logbook) {
    /** Recette prévue : [servings] choisi sur le téléphone (0 : celui de la recette). */
    data class Planned(val id: String, val servings: Int, val addedMs: Long)

    @Volatile var planned: List<Planned> = emptyList()
        private set
    @Volatile var reachable = false
        private set
    /** Recette envoyée depuis le téléphone, pas encore ouverte ([at] : heure de l'envoi, ms). */
    data class Sent(val id: String, val servings: Int, val at: Long)
    @Volatile var sent: Sent? = null
        private set
    /** Rappel du jour envoyé par le serveur maison (ex. le médicament du matin) : fait ou à faire. */
    data class Reminder(val id: String, val label: String, val icon: String, val done: Boolean)
    @Volatile var reminders: List<Reminder> = emptyList()
        private set
    /** Appuis sur le robot pas encore reçus par le serveur : id → fait. */
    private val pendingReminder = LinkedHashMap<String, Boolean>()
    /** « À la une » de la semaine (thème et recettes), relu sur le serveur maison toutes les 30 min. */
    data class Featured(val theme: String, val text: String, val ids: List<String>)
    @Volatile var featured: Featured? = null
        private set
    private var featuredAt = 0L
    private val thread = HandlerThread("toque-maison").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val listeners = ArrayList<() -> Unit>()
    /** Changements faits sur le robot pas encore reçus par le serveur : id → présent ou non. */
    private val pendingFav = LinkedHashMap<String, Boolean>()
    private val pendingPlan = LinkedHashMap<String, Int?>()
    /** Cuissons pas encore reçues par le serveur : (id, heure ms). */
    private val pendingCooked = ArrayList<Pair<String, Long>>()
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            worker.postDelayed(this, PERIOD_MS)
        }
    }

    fun start() {
        worker.removeCallbacks(tick)
        worker.post(tick)
        if (!ambientWatch) {
            ambientWatch = true
            Thread({ watchAmbient() }, "toque-ambiance").apply { isDaemon = true }.start()
        }
    }

    // ---------------------------------------------------------------- écran d'ambiance
    /** Vrai quand le serveur demande l'écran d'ambiance (présence dans la cuisine, hors nuit). */
    @Volatile var ambient = false
        private set
    @Volatile private var ambientWatch = false
    private val ambientListeners = ArrayList<(Boolean) -> Unit>()

    fun onAmbient(l: (Boolean) -> Unit): () -> Unit {
        synchronized(ambientListeners) { ambientListeners += l }
        return { synchronized(ambientListeners) { ambientListeners -= l } }
    }

    /** Attente longue : le serveur répond dès que la présence ou la nuit change (25 s au plus). */
    private fun watchAmbient() {
        var presence = false
        var night = false
        while (true) {
            if (!HomeServer.configured(prefs)) {
                pause(30_000)
                continue
            }
            try {
                val r = Json.parse(HomeServer.call(prefs, "GET",
                    "/api/ecran/attente?presence=${if (presence) 1 else 0}&nuit=${if (night) 1 else 0}", timeoutMs = 15_000)).obj()
                presence = r.bool("presence") ?: false
                night = r.bool("nuit") ?: false
                val wanted = r.bool("ambiance") ?: false
                if (wanted != ambient) {
                    ambient = wanted
                    main.post { for (l in synchronized(ambientListeners) { ArrayList(ambientListeners) }) l(wanted) }
                }
            } catch (e: Exception) {
                // 403 : écran non autorisé pour ce robot sur le serveur ; on réessaie rarement.
                pause(if (e.message?.contains("403") == true) 300_000L else 15_000L)
            }
        }
    }

    /** Contenu de l'écran d'ambiance (cartes génériques préparées par le serveur) ; null si indisponible. */
    fun ambientContent(): Map<String, Any?>? = try {
        // « minuterie=1 » : ce robot affiche la carte minuterie (sinon le serveur met des boutons simples).
        Json.parse(HomeServer.call(prefs, "GET", "/api/ecran?minuterie=1")).obj()
    } catch (_: Exception) {
        null
    }

    fun ambientAction(id: String): Boolean = try {
        HomeServer.call(prefs, "POST", "/api/ecran/action", Json.write(mapOf("id" to id)))
        true
    } catch (_: Exception) {
        false
    }

    private fun pause(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    /** Relecture immédiate (après un changement de réglage, ou à l'affichage d'un écran). */
    fun refreshSoon() = worker.post { refresh() }

    fun onChange(l: () -> Unit): () -> Unit {
        synchronized(listeners) { listeners += l }
        return { synchronized(listeners) { listeners -= l } }
    }

    private fun notifyChanged() = main.post { for (l in synchronized(listeners) { ArrayList(listeners) }) l() }

    /** Appui sur un rappel : affiché tout de suite, envoyé au serveur (et réessayé tant qu'il ne l'a pas reçu). */
    fun setReminder(id: String, done: Boolean) {
        reminders = reminders.map { if (it.id == id) it.copy(done = done) else it }
        notifyChanged()
        worker.post {
            synchronized(pendingReminder) { pendingReminder[id] = done }
            flush()
        }
    }

    fun isPlanned(id: String): Boolean = planned.any { it.id == id }

    fun plannedServings(id: String): Int = planned.firstOrNull { it.id == id }?.servings ?: 0

    fun setFavorite(id: String, favorite: Boolean) {
        repo.setFavorite(id, favorite)
        if (!HomeServer.configured(prefs)) return
        worker.post {
            synchronized(pendingFav) { pendingFav[id] = favorite }
            flush()
        }
    }

    /** Ajoute ([servings] non nul) ou retire (null) une recette de « À cuisiner ». */
    fun setPlanned(id: String, servings: Int?) {
        val now = System.currentTimeMillis()
        planned = if (servings == null) planned.filter { it.id != id }
        else planned.filter { it.id != id } + Planned(id, servings, now)
        notifyChanged()
        worker.post {
            synchronized(pendingPlan) { pendingPlan[id] = servings }
            flush()
        }
    }

    /** La recette envoyée a été ouverte sur le robot : le serveur l'oublie. */
    fun ackSent(at: Long) {
        sent = null
        worker.post {
            try {
                HomeServer.call(prefs, "DELETE", "/api/envoyer?at=$at")
            } catch (e: Exception) {
                log.write("maison", "envoi non acquitté : ${e.message}")
            }
        }
    }

    /** Une cuisson réelle (programme lancé ou recette terminée) : notée dans l'historique du foyer. */
    fun reportCooked(id: String) {
        if (!HomeServer.configured(prefs)) return
        val at = System.currentTimeMillis()
        worker.post {
            synchronized(pendingCooked) { pendingCooked += id to at }
            flush()
        }
    }

    /** Recette cuisinée jusqu'au bout : elle quitte « À cuisiner ». */
    fun cooked(id: String) {
        if (isPlanned(id)) setPlanned(id, null)
    }

    /** Liste de courses vers Home Assistant, par le serveur maison. */
    fun sendShopping(recipe: String, servings: Int, items: List<String>, done: (String?) -> Unit) {
        worker.post {
            val err = try {
                HomeServer.call(prefs, "POST", "/api/courses",
                    Json.write(linkedMapOf("recette" to recipe, "portions" to servings, "articles" to items)))
                null
            } catch (e: Exception) {
                tr("Serveur maison injoignable : %s", e.message ?: e.javaClass.simpleName)
            }
            main.post { done(err) }
        }
    }

    private fun flush(): Boolean {
        if (!HomeServer.configured(prefs)) return false
        try {
            for ((id, fav) in synchronized(pendingFav) { LinkedHashMap(pendingFav) }) {
                HomeServer.call(prefs, if (fav) "PUT" else "DELETE", "/api/favoris/" + HomeServer.path(id))
                synchronized(pendingFav) { if (pendingFav[id] == fav) pendingFav.remove(id) }
            }
            for ((id, servings) in synchronized(pendingPlan) { LinkedHashMap(pendingPlan) }) {
                if (servings == null) HomeServer.call(prefs, "DELETE", "/api/a-cuisiner/" + HomeServer.path(id))
                else HomeServer.call(prefs, "PUT", "/api/a-cuisiner/" + HomeServer.path(id), Json.write(mapOf("portions" to servings)))
                synchronized(pendingPlan) { if (pendingPlan[id] == servings) pendingPlan.remove(id) }
            }
            for ((id, done) in synchronized(pendingReminder) { LinkedHashMap(pendingReminder) }) {
                HomeServer.call(prefs, "POST", "/api/rappel", Json.write(mapOf("id" to id, "fait" to done)))
                synchronized(pendingReminder) { if (pendingReminder[id] == done) pendingReminder.remove(id) }
            }
            for ((id, at) in synchronized(pendingCooked) { ArrayList(pendingCooked) }) {
                HomeServer.call(prefs, "POST", "/api/cuisinees", Json.write(mapOf("id" to id, "at" to at)))
                synchronized(pendingCooked) { pendingCooked.remove(id to at) }
            }
            // Seulement une fois la base chargée : avant, la liste des cuissons est encore vide.
            if (!prefs.homeCookedSent && repo.loaded) {
                // Première fois : les cuissons déjà connues du robot (nombre et dernière date).
                val all = repo.cookedAll().map { (id, u) -> mapOf("id" to id, "count" to u.count, "last" to u.lastMs) }
                HomeServer.call(prefs, "POST", "/api/cuisinees", Json.write(mapOf("historique" to all)))
                prefs.homeCookedSent = true
            }
            return true
        } catch (e: Exception) {
            log.write("maison", "envoi différé : ${e.message}")
            return false
        }
    }

    private fun refresh() {
        if (!HomeServer.configured(prefs)) {
            if (planned.isNotEmpty() || reachable) {
                planned = emptyList()
                reachable = false
                notifyChanged()
            }
            return
        }
        try {
            if (!flush()) throw IOException("envoi en attente")
            if (!prefs.homeMerged) {
                // Première connexion : les favoris du robot rejoignent ceux du foyer (rien n'est retiré).
                val mine = repo.index.entries.filter { it.favorite }.map { it.id }
                HomeServer.call(prefs, "POST", "/api/favoris", Json.write(mapOf("ids" to mine)))
                prefs.homeMerged = true
            }
            val state = Json.parse(HomeServer.call(prefs, "GET", "/api/etat")).obj()
            val favs = state["favoris"].list().mapNotNull { it as? String }.toHashSet()
            val plan = state["aCuisiner"].list().mapNotNull { e ->
                val m = e.obj()
                val id = m.str("id") ?: return@mapNotNull null
                Planned(id, m.int("portions") ?: 0, (m["ajout"] as? Number)?.toLong() ?: 0L)
            }
            // Un changement local pas encore parti l'emporte sur l'état relu.
            synchronized(pendingFav) { for ((id, f) in pendingFav) if (f) favs += id else favs -= id }
            repo.replaceFavorites(favs)
            val sentNow = state["envoi"]?.obj()?.let { e ->
                val id = e.str("id") ?: return@let null
                Sent(id, e.int("portions") ?: 0, (e["at"] as? Number)?.toLong() ?: 0L)
            }
            // Une recette envoyée en attente (cuisson en cours) est reproposée à chaque relecture.
            val rems = state["rappels"].list().mapNotNull { e ->
                val m = e.obj()
                val id = m.str("id") ?: return@mapNotNull null
                // Un appui pas encore parti l'emporte sur l'état relu.
                val done = synchronized(pendingReminder) { pendingReminder[id] } ?: (m.bool("fait") == true)
                Reminder(id, m.str("libelle").orEmpty(), m.str("icone").orEmpty(), done)
            }
            val changed = plan != planned || !reachable || sentNow != sent || sentNow != null || rems != reminders
            reminders = rems
            sent = sentNow
            planned = plan
            reachable = true
            if (changed) notifyChanged()
            refreshFeatured()
            val maj = (state["maj"] as? Number)?.toLong() ?: 0L
            if (maj > prefs.lastUpdateAt) onUpdateRequested?.invoke(maj)
            val version = state.str("catalogue").orEmpty()
            if (version.isNotEmpty() && version != prefs.homeCatalog && prefs.autoSync) onNewCatalog?.invoke()
        } catch (e: Exception) {
            if (reachable) {
                reachable = false
                notifyChanged()
            }
            log.write("maison", "serveur injoignable : ${e.message}")
        }
    }

    /** Semaine « À la une » en cours (le serveur choisit ; ancien serveur sans cette route : rien). */
    private fun refreshFeatured() {
        val now = System.currentTimeMillis()
        if (now - featuredAt < FEATURED_MS) return
        featuredAt = now
        val f = try {
            val weeks = Json.parse(HomeServer.call(prefs, "GET", "/api/une")).obj()["semaines"].list().map { it.obj() }
            val w = weeks.firstOrNull { it.bool("enCours") == true } ?: weeks.firstOrNull()
            w?.let { m ->
                val ids = m["recettes"].list().mapNotNull { it.obj().str("id") }
                if (ids.isEmpty()) null else Featured(m.str("theme").orEmpty(), m.str("texte").orEmpty(), ids)
            }
        } catch (e: Exception) {
            log.write("maison", "à la une : ${e.message}")
            featured
        }
        if (f != featured) {
            featured = f
            notifyChanged()
        }
    }

    /** Appelé (fil du lien) quand le serveur demande une mise à jour de Toque ([Long] : heure de la demande). */
    @Volatile var onUpdateRequested: ((Long) -> Unit)? = null

    /** Appelé (fil du lien) quand le serveur annonce un nouveau catalogue. */
    @Volatile var onNewCatalog: (() -> Unit)? = null

    companion object {
        private const val FEATURED_MS = 30 * 60_000L
        /** Relecture : assez souvent pour qu'une recette envoyée du téléphone s'ouvre vite. */
        const val PERIOD_MS = 20_000L
    }
}
