package fr.hadrienrose.point

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Les règles PURES de l'app (testées sans Android, app/src/test) : où la fenêtre peut aller et ce qu'elle peut charger,
 * le fichier confiné d'une photo, ce que demande un champ <input type="file">, le partage, les versions.
 */
object Rules {
    /** Le site de Prisme : la fenêtre n'y va que pour Point dossiers (`/point`) et le retour du login Access. */
    const val HOST = "chat.hadrien-rose.com"
    private val NAV_EXACT = setOf("/point")
    private val NAV_PREFIXES = listOf("/point/", "/cdn-cgi/access/")
    /** Le login Cloudflare Access (code par e-mail) : autorisé dans la fenêtre. */
    private val LOGIN_HOSTS = listOf("cloudflareaccess.com")
    /** Les adresses des APK publiées (l'Updater n'en télécharge aucune autre). */
    const val RELEASES = "https://github.com/hadrien-rose/point-android/releases/download/"

    val ZONE: ZoneId = ZoneId.of("Europe/Paris")
    const val DAY_MS = 24 * 3600 * 1000L

    private val PHOTO_RE = Regex("^photo-[0-9]{8}-[0-9]{6}(-[0-9]{1,3})?\\.jpg$")
    private val IMAGE_EXT = setOf(".png", ".jpg", ".jpeg", ".gif", ".webp", ".heic", ".heif")

    fun isSiteHost(host: String?): Boolean = host.equals(HOST, ignoreCase = true)

    fun isLoginHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val h = host.lowercase()
        return LOGIN_HOSTS.any { h == it || h.endsWith(".$it") }
    }

    /** Un chemin propre : absolu, sans « . » ni « .. », sans point, barre ou antislash encodés, sans « // ». */
    fun isCleanPath(path: String?): Boolean {
        if (path == null || !path.startsWith("/")) return false
        val low = path.lowercase()
        if ('\\' in path || "//" in path || "%2e" in low || "%2f" in low || "%5c" in low) return false
        return path.split('/').none { it == "." || it == ".." }
    }

    /** La fenêtre peut-elle aller là ? Point dossiers et le login Access ; le reste de Prisme (chat, Mails) s'ouvre ailleurs. */
    fun canNavigate(scheme: String?, host: String?, path: String?): Boolean {
        if (!scheme.equals("https", ignoreCase = true)) return false
        if (isLoginHost(host)) return true
        if (!isSiteHost(host)) return false
        val p = if (path.isNullOrEmpty()) "/" else path
        return isCleanPath(p) && (p in NAV_EXACT || NAV_PREFIXES.any { p.startsWith(it) })
    }

    /**
     * La page affichée (`pageHost`) peut-elle charger cette adresse ? Point dossiers charge l'API de Prisme (tableau, Claude,
     * pièces jointes) sur son propre site ; le login Cloudflare charge ce qu'il veut.
     */
    fun canLoad(pageHost: String?, scheme: String?, host: String?, path: String?): Boolean {
        if (!scheme.equals("https", ignoreCase = true)) return false
        if (isSiteHost(host)) return isCleanPath(if (path.isNullOrEmpty()) "/" else path)
        if (isLoginHost(host)) return true
        return isLoginHost(pageHost)
    }

    // ---------- les fichiers : <input type="file" accept=… capture=…> ----------

    fun acceptList(types: Array<String>?): List<String> =
        (types ?: emptyArray()).flatMap { it.split(',') }.map { it.trim().lowercase() }.filter { it.isNotEmpty() }

    private fun isImageType(t: String) = t.startsWith("image/") || t in IMAGE_EXT

    fun imagesOnly(accept: List<String>): Boolean = accept.isNotEmpty() && accept.all { isImageType(it) }

    /** Le champ accepte au moins une image : l'appareil photo est proposé à côté des fichiers. Rien de précisé = tout. */
    fun acceptsImages(accept: List<String>): Boolean = accept.isEmpty() || accept.any { isImageType(it) }

    fun cameraDirect(accept: List<String>, capture: Boolean): Boolean = capture && imagesOnly(accept)

    /** Le type demandé au sélecteur d'Android : les images pour un champ d'images, sinon tout (l'import Keep : un .zip). */
    fun pickerMime(accept: List<String>): String = if (imagesOnly(accept)) "image/*" else "*/*"

    fun pickResult(chosen: List<String>, photo: String?, photoBytes: Long): List<String> = when {
        chosen.isNotEmpty() -> chosen
        photo != null && photoBytes > 0 -> listOf(photo)
        else -> emptyList()
    }

    fun photoName(now: Long, k: Int = 0): String {
        val s = Instant.ofEpochMilli(now).atZone(ZONE).format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        return if (k > 0) "photo-$s-$k.jpg" else "photo-$s.jpg"
    }

    fun photoFile(root: File, name: String?): File? {
        if (name == null || !PHOTO_RE.matches(name)) return null
        val f = File(root, name)
        val rootC = root.canonicalFile.path + File.separator
        return if (f.canonicalFile.path.startsWith(rootC)) f else null
    }

    // ---------- enregistrer un fichier de la page (.md, photo, export) ----------

    /** Un nom de fichier sûr pour Téléchargements. */
    fun downloadName(name: String?): String {
        val clean = (name ?: "").substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\u0000-\\u001f<>:\"|?*]"), "_").trim().trimStart('.').take(120)
        return clean.ifEmpty { "point" }
    }

    /** Le plafond d'un fichier passé par le pont (base64 en mémoire). */
    const val SAVE_MAX_BYTES = 200L * 1024 * 1024

    // ---------- les versions ----------

    fun isNewer(latestCode: Int, installedCode: Int): Boolean = latestCode > installedCode

    fun shouldPrompt(latestCode: Int, installedCode: Int, promptedCode: Int, promptedAt: Long, now: Long): Boolean =
        isNewer(latestCode, installedCode) && (promptedCode != latestCode || now - promptedAt >= DAY_MS)

    /** Une APK publiée par ce dépôt, en HTTPS, et rien d'autre. */
    fun isReleaseApk(url: String?): Boolean =
        url != null && url.startsWith(RELEASES) && url.endsWith(".apk") && isCleanPath(url.removePrefix("https://github.com"))
}
