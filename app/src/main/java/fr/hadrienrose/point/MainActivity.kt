package fr.hadrienrose.point

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.OutputStream

/**
 * L'app Point dossiers = LA PAGE DE PRISME `chat.hadrien-rose.com/point` (le tableau dossier › volet › actions, et Claude à
 * côté) dans une WebView, telle quelle : tout ce qui change dans Prisme arrive dans l'app sans nouvelle APK. L'app n'ajoute
 * que les pièces jointes (fichiers, appareil photo), les téléchargements (Téléchargements) et la mise à jour en deux
 * touchers. La fenêtre ne va que sur /point et le login Cloudflare ; le chat, Mails et tout autre lien s'ouvrent ailleurs.
 */
class MainActivity : Activity() {
    companion object {
        const val SITE = BuildConfig.SITE
        const val START_URL = "$SITE/point"
        const val ACTION_CHECK = "fr.hadrienrose.point.CHECK_UPDATE"
        const val REQ_FILES = 21
        private const val CHUNK = 512 * 1024   // octets par morceau passé par le pont (en base64 : ~700 Ko)

        /**
         * Posé dans la page à chaque chargement : un lien <a download href="blob:…">.click() (les trois téléchargements
         * de la webapp) passe par l'app, par morceaux, au lieu d'être perdu (une WebView ne sait pas télécharger un blob).
         */
        private const val DOWNLOAD_HOOK_JS = """(function(){
if(window.__pointApp||!window.PointNative)return;window.__pointApp=1;
var orig=HTMLAnchorElement.prototype.click;
HTMLAnchorElement.prototype.click=function(){
 var h=String(this.href||'');
 if(!this.hasAttribute('download')||(h.indexOf('blob:')!==0&&h.indexOf('data:')!==0))return orig.apply(this,arguments);
 var name=this.getAttribute('download')||'point';
 fetch(h).then(function(r){return r.blob();}).then(async function(b){
  var id=PointNative.saveBegin(name,b.type||'application/octet-stream',b.size);
  if(!id)return;
  for(var o=0;o<b.size;o+=%CHUNK%){
   var s=await new Promise(function(res,rej){var fr=new FileReader();fr.onload=function(){res(String(fr.result));};fr.onerror=rej;fr.readAsDataURL(b.slice(o,o+%CHUNK%));});
   if(!PointNative.saveChunk(id,s.slice(s.indexOf(',')+1)))return;
  }
  PointNative.saveEnd(id);
 }).catch(function(e){PointNative.saveFail(String(e&&e.message||e));});
};})();"""

    }

    lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var pageHost: String = ""
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var photo: File? = null
    private var pendingInstall = false
    private var progress: AlertDialog? = null


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#101010")) }
        web = WebView(this)
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        fitBars(root)
        setupWeb()
        PhotoProvider.purge(this)
        if (savedInstanceState == null || !web.restoreState(savedInstanceState).let { it != null }) {
            web.loadUrl(START_URL)
        }
        handleIntent(intent, false)
        Updater.checkLater(this) { info -> main.post { if (!isFinishing && Updater.shouldPrompt(this, info)) showUpdate(info) } }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    /** Android 15 dessine l'app sous les barres du système : la page garde sa place, le clavier ne cache pas la saisie. */
    private fun fitBars(root: FrameLayout) {
        if (Build.VERSION.SDK_INT < 30) return
        window.setDecorFitsSystemWindows(false)
        window.insetsController?.setSystemBarsAppearance(0,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            WindowInsets.CONSUMED
        }
    }

    private fun setupWeb() {
        val s: WebSettings = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true           // localStorage (la file d'attente) ; IndexedDB et le service worker suivent
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.setSupportMultipleWindows(false)   // un lien target=_blank passe par shouldOverrideUrlLoading
        s.javaScriptCanOpenWindowsAutomatically = false
        s.userAgentString = s.userAgentString + " PointApp/" + BuildConfig.VERSION_NAME
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(web, true)   // le login Cloudflare Access passe par cloudflareaccess.com puis revient
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (Rules.canNavigate(u.scheme, u.host, u.path)) return false
                openOutside(u)
                return true
            }
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                val scheme = u.scheme?.lowercase()
                if (scheme != "http" && scheme != "https") return null      // data:, blob: (photos pas encore envoyées)
                if (request.isForMainFrame) {
                    if (!Rules.canNavigate(u.scheme, u.host, u.path)) return blocked()
                    pageHost = u.host ?: ""
                    return null
                }
                return if (Rules.canLoad(pageHost, u.scheme, u.host, u.path)) null else blocked()
            }
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                if (url.startsWith("http")) pageHost = Uri.parse(url).host ?: ""
            }
            override fun onPageFinished(view: WebView, url: String) {
                CookieManager.getInstance().flush()
                if (!Rules.isSiteHost(Uri.parse(url).host)) return
                view.evaluateJavascript(DOWNLOAD_HOOK_JS.replace("%CHUNK%", CHUNK.toString()), null)
            }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (request.isForMainFrame && Rules.isSiteHost(request.url.host)) showOffline(error.description?.toString() ?: "")
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) { request.deny() }
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean =
                chooseFiles(cb, params)
        }
        web.setDownloadListener { url, _, _, _, _ -> if (!url.startsWith("blob:") && !url.startsWith("data:")) openOutside(Uri.parse(url)) }
        web.addJavascriptInterface(NativeBridge(), "PointNative")
    }

    // ---------- le pont : téléchargements et partage ----------

    /** Un enregistrement en cours dans Téléchargements (MediaStore), par morceaux. */
    private class Saving(val uri: Uri, val out: OutputStream, val name: String, val max: Long) { var written = 0L }
    private val savings = HashMap<String, Saving>()

    /** Le pont n'écoute que la page de Point dossiers (jamais le login, jamais une autre page). */
    inner class NativeBridge {
        private fun ok() = Rules.isSiteHost(pageHost)

        /** Le verrou de Prisme (Verrou), sur sa seule page : la réponse y revient par `window.verrouSigne`. */
        @JavascriptInterface
        fun verrouSigner(defi: String?) {
            if (!ok()) return
            main.post { if (!isFinishing) Verrou.signer(this@MainActivity, defi) { if (ok()) web.evaluateJavascript(Verrou.js(it), null) } }
        }

        @JavascriptInterface
        fun saveBegin(name: String?, mime: String?, size: Double): String {
            if (!ok() || size < 0 || size > Rules.SAVE_MAX_BYTES) { toastMain(getString(R.string.save_failed, "taille")); return "" }
            val fname = Rules.downloadName(name)
            return try {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fname)
                    put(MediaStore.Downloads.MIME_TYPE, mime?.substringBefore(';')?.takeIf { it.contains('/') } ?: "application/octet-stream")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IllegalStateException("MediaStore")
                val out = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("écriture")
                val id = java.util.UUID.randomUUID().toString()
                synchronized(savings) { savings[id] = Saving(uri, out, fname, size.toLong()) }
                id
            } catch (e: Exception) { toastMain(getString(R.string.save_failed, e.message ?: "")); "" }
        }

        @JavascriptInterface
        fun saveChunk(id: String?, b64: String?): Boolean {
            val sv = synchronized(savings) { savings[id] } ?: return false
            return try {
                val bytes = Base64.decode(b64 ?: "", Base64.DEFAULT)
                sv.written += bytes.size
                if (sv.written > sv.max) throw IllegalStateException("taille")
                sv.out.write(bytes); true
            } catch (e: Exception) { abort(id!!, e.message ?: ""); false }
        }

        @JavascriptInterface
        fun saveEnd(id: String?) {
            val sv = synchronized(savings) { savings.remove(id) } ?: return
            try {
                sv.out.close()
                contentResolver.update(sv.uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                toastMain(getString(R.string.saved, sv.name))
            } catch (e: Exception) { try { contentResolver.delete(sv.uri, null, null) } catch (_: Exception) { }; toastMain(getString(R.string.save_failed, e.message ?: "")) }
        }

        @JavascriptInterface
        fun saveFail(msg: String?) { if (ok()) toastMain(getString(R.string.save_failed, (msg ?: "").take(80))) }

        private fun abort(id: String, msg: String) {
            val sv = synchronized(savings) { savings.remove(id) } ?: return
            try { sv.out.close() } catch (_: Exception) { }
            try { contentResolver.delete(sv.uri, null, null) } catch (_: Exception) { }
            toastMain(getString(R.string.save_failed, msg.take(80)))
        }

    }

    private fun toastMain(msg: String) = main.post { if (!isFinishing) Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    private fun blocked() = WebResourceResponse("text/plain", "utf-8", 403, "Forbidden",
        mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))

    // ---------- les champs <input type="file"> de la page ----------

    private fun chooseFiles(cb: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean {
        fileCallback?.onReceiveValue(null)
        fileCallback = cb
        photo = null
        val accept = Rules.acceptList(params.acceptTypes)
        val camera = if (Rules.acceptsImages(accept)) cameraIntent() else null
        val intent = if (Rules.cameraDirect(accept, params.isCaptureEnabled) && camera != null) camera else {
            val pick = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType(Rules.pickerMime(accept))
            if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            Intent.createChooser(pick, getString(R.string.pick_title)).apply {
                if (camera != null) putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camera))
            }
        }
        return try { startActivityForResult(intent, REQ_FILES); true } catch (_: ActivityNotFoundException) {
            fileCallback = null; photo?.delete(); photo = null; false
        }
    }

    private fun cameraIntent(): Intent? {
        val i = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        val apps = packageManager.queryIntentActivities(i, 0)
        if (apps.isEmpty()) return null
        val f = try { PhotoProvider.newPhoto(this) } catch (_: Exception) { return null }
        val uri = PhotoProvider.uriFor(this, f)
        photo = f
        val grant = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION
        apps.forEach { grantUriPermission(it.activityInfo.packageName, uri, grant) }
        return i.putExtra(MediaStore.EXTRA_OUTPUT, uri).addFlags(grant).apply { clipData = ClipData.newRawUri("", uri) }
    }

    private fun filesResult(resultCode: Int, data: Intent?) {
        val cb = fileCallback ?: return
        fileCallback = null
        val p = photo; photo = null
        val chosen = ArrayList<String>()
        if (resultCode == RESULT_OK && data != null) {
            val clip = data.clipData
            if (clip != null) for (k in 0 until clip.itemCount) clip.getItemAt(k).uri?.let { chosen.add(it.toString()) }
            else data.data?.let { chosen.add(it.toString()) }
        }
        val pUri = p?.let { PhotoProvider.uriFor(this, it).toString() }
        val out = if (resultCode == RESULT_OK) Rules.pickResult(chosen.filter { it != pUri }, pUri, p?.length() ?: 0) else emptyList()
        if (p != null && pUri !in out) p.delete()
        if (p != null) revokeUriPermission(PhotoProvider.uriFor(this, p), Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        cb.onReceiveValue(if (out.isEmpty()) null else out.map { Uri.parse(it) }.toTypedArray())
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_FILES) filesResult(resultCode, data) else super.onActivityResult(requestCode, resultCode, data)
    }

    private fun handleIntent(i: Intent?, fresh: Boolean = true) {
        if (i?.action == ACTION_CHECK) main.post { checkNow() }
    }

    // ---------- la mise à jour ----------

    private fun checkNow() {
        Toast.makeText(this, R.string.checking, Toast.LENGTH_SHORT).show()
        Thread {
            val r = Updater.check(this)
            main.post {
                if (isFinishing) return@post
                when {
                    !r.optBoolean("ok") -> Toast.makeText(this, getString(R.string.check_failed, r.optString("error")), Toast.LENGTH_LONG).show()
                    r.optBoolean("available") -> showUpdate(r)
                    else -> Toast.makeText(this, getString(R.string.up_to_date, BuildConfig.VERSION_NAME), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun showUpdate(info: JSONObject) {
        val latest = info.optJSONObject("latest") ?: return
        Updater.markPrompted(this, info)
        val size = latest.optLong("size")
        val msg = StringBuilder()
        latest.optString("notes").takeIf { it.isNotBlank() }?.let { msg.append(it).append("\n\n") }
        msg.append(getString(R.string.upd_installed, BuildConfig.VERSION_NAME))
        if (size > 0) msg.append(" · ").append(String.format("%.1f Mo", size / 1048576.0))
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(getString(R.string.upd_title, latest.optString("name")))
            .setMessage(msg.toString())
            .setPositiveButton(R.string.upd_go) { _, _ -> startInstall() }
            .setNegativeButton(R.string.later, null)
            .show()
    }

    private fun startInstall() {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstall = true
            AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.unknown_title).setMessage(R.string.unknown_body)
                .setPositiveButton(R.string.unknown_open) { _, _ ->
                    try { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) } catch (_: Exception) { }
                }
                .setNegativeButton(R.string.later) { _, _ -> pendingInstall = false }
                .show()
            return
        }
        pendingInstall = false
        val dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(R.string.upd_running).setMessage(getString(R.string.upd_download, 0)).setCancelable(false).show()
        progress = dlg
        val r = Updater.install(this) { ev, data ->
            main.post {
                when (ev) {
                    "update-progress" -> {
                        val total = data.optLong("total"); val done = data.optLong("done")
                        dlg.setMessage(if (data.optBoolean("verified")) getString(R.string.upd_verified)
                            else getString(R.string.upd_download, if (total > 0) (done * 100 / total).toInt() else 0))
                    }
                    "update-ready" -> { dlg.dismiss(); Toast.makeText(this, R.string.upd_confirm, Toast.LENGTH_LONG).show() }
                    "update-error" -> {
                        dlg.dismiss()
                        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                            .setTitle(R.string.upd_failed).setMessage(data.optString("error")).setPositiveButton(R.string.close, null).show()
                    }
                }
            }
        }
        if (!r.optBoolean("ok")) {
            dlg.dismiss()
            Toast.makeText(this, getString(R.string.upd_refused, r.optString("error")), Toast.LENGTH_LONG).show()
        }
    }

    // ---------- le reste ----------

    /** Pas de réseau ET pas de copie (première ouverture) : une page minimale, Réessayer. */
    private fun showOffline(detail: String) {
        val html = """<!doctype html><html lang="fr"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<body style="margin:0;background:#101010;color:#fdfbf0;font:16px system-ui;display:flex;min-height:100vh;align-items:center;justify-content:center;text-align:center">
<div style="padding:24px;max-width:360px"><h2 style="font-weight:600;margin:0 0 10px">${getString(R.string.offline_title)}</h2>
<p style="color:#a8a39a;line-height:1.45">${getString(R.string.offline_body)}</p><p style="color:#6b675f;font-size:12px">${detail.replace("<", "&lt;")}</p>
<a href="$START_URL" style="display:inline-block;margin-top:14px;padding:12px 22px;border-radius:999px;background:#fdfbf0;color:#101010;text-decoration:none;font-weight:600">${getString(R.string.offline_retry)}</a></div></body></html>"""
        web.loadDataWithBaseURL("about:blank", html, "text/html", "utf-8", null)
    }

    private fun openOutside(u: Uri) {
        val s = u.scheme?.lowercase()
        if (s != "https" && s != "http" && s != "mailto" && s != "tel") return
        try { startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Retour = une couche de la page (elle tient son historique : liste ouverte, fil, réglages) ; au bout, l'app passe derrière
        if (web.canGoBack() && Rules.isSiteHost(pageHost)) web.goBack() else moveTaskToBack(true)
    }

    override fun onNewIntent(intent: Intent?) { super.onNewIntent(intent); setIntent(intent); handleIntent(intent) }

    override fun onResume() {
        super.onResume()
        if (pendingInstall && packageManager.canRequestPackageInstalls()) startInstall()
    }

    override fun onDestroy() {
        fileCallback?.onReceiveValue(null); fileCallback = null
        progress?.dismiss()
        synchronized(savings) { savings.values.forEach { try { it.out.close(); contentResolver.delete(it.uri, null, null) } catch (_: Exception) { } }; savings.clear() }
        web.destroy()
        super.onDestroy()
    }
}
