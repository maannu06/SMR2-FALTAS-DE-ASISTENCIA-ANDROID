package es.smr2.controlfaltas

import android.annotation.SuppressLint
import android.content.Context
import android.app.Presentation
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.util.DisplayMetrics
import android.view.ViewGroup
import android.widget.FrameLayout
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * El «motor» de la app. Tiene dos navegadores ocultos (WebView):
 *  - motor: carga assets/motor/motor.html, que es la misma lógica que la app de Windows (en JavaScript).
 *  - lector: el navegador con el que el motor abre Educamos y la web de FP. No se ve nunca, pero está
 *    puesto en una «pantalla virtual» de 1280 × 900 (como un monitor de ordenador que no existe), para que
 *    Android lo dibuje de verdad. Si un WebView no está en ninguna pantalla, Android lo «duerme» y Educamos
 *    no termina de abrir menús como el panel de aplicaciones.
 * Esta clase hace de puente: guarda los datos, cifra la contraseña, manda notificaciones
 * y le pasa a la pantalla (MainActivity) lo que tiene que enseñar.
 * Existe una sola vez mientras la app está viva (la usan la pantalla y la tarea de segundo plano).
 */
@SuppressLint("SetJavaScriptEnabled", "StaticFieldLeak")
class Motor private constructor(private val ctx: Context) {

    companion object {
        const val URL_INICIO = "https://educamosclm.castillalamancha.es/s/home"
        const val HOST_SSO = "cerbero.jccm.es"
        const val BASE_FP = "https://educacion.castillalamancha.es"
        private const val ANCHO = 1280
        private const val ALTO = 900
        // Que Educamos vea un Chrome de ordenador (en la versión de móvil algunos botones cambian)
        const val AGENTE = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

        @Volatile private var unico: Motor? = null
        /** Hay que llamarlo desde el hilo principal. */
        fun obtener(ctx: Context): Motor = unico ?: Motor(ctx.applicationContext).also { unico = it }

        /**
         * Prepara un WebView para Educamos (lo usan el lector oculto y la pantalla de inicio de sesión).
         * Educamos abre «Seguimiento Educativo» en una ventana nueva y le manda datos ocultos (un formulario POST).
         * Por eso la ventana nueva se crea de verdad (con esos datos) y se le pasa a quien la tenga que enseñar:
         * alAbrir(nueva) cuando Educamos abre una ventana, alCerrar(ventana) cuando la cierra.
         */
        fun prepararNavegador(w: WebView, alAbrir: (WebView) -> Unit, alCerrar: (WebView) -> Unit) {
            w.settings.javaScriptEnabled = true
            w.settings.domStorageEnabled = true
            w.settings.userAgentString = AGENTE
            w.settings.useWideViewPort = true
            w.settings.loadWithOverviewMode = true
            w.settings.setSupportMultipleWindows(true)
            w.settings.javaScriptCanOpenWindowsAutomatically = true
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
            w.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                    val nueva = WebView(view.context)
                    prepararNavegador(nueva, alAbrir, alCerrar)
                    nueva.webViewClient = WebViewClient()
                    alAbrir(nueva)
                    (resultMsg.obj as WebView.WebViewTransport).webView = nueva
                    resultMsg.sendToTarget()
                    return true
                }
                override fun onCloseWindow(window: WebView) { alCerrar(window) }
            }
        }
    }

    private val principal = Handler(Looper.getMainLooper())
    private val archivoDatos = File(ctx.filesDir, "datos.json")
    val archivoRegistro = File(ctx.filesDir, "registro.txt")

    private var pantallaVirtual: VirtualDisplay? = null
    private var imagenes: ImageReader? = null
    /** Si los navegadores se han podido poner en la pantalla virtual (si no, funcionan "dormidos"). */
    @Volatile var lectorEnPantalla = false
        private set
    private val presentacion: Presentation? = crearPantalla()
    private val ctxVistas: Context = presentacion?.context ?: ctx
    private val motor = WebView(ctxVistas)
    private val lector = WebView(ctxVistas)
    private var caja: FrameLayout? = null
    /** Navegador en el que se está leyendo: el lector o la ventana nueva que ha abierto Educamos (Seguimiento Educativo). */
    private var actual: WebView = lector
    private val ventanas = mutableListOf<WebView>()
    private var listo = false
    private val cola = mutableListOf<String>()

    /** Lo que la pantalla tiene que saber (los pone MainActivity mientras está abierta). */
    var alEnviar: ((String) -> Unit)? = null
    var alResponder: ((String, String) -> Unit)? = null
    @Volatile var ocupado = false
        private set
    @Volatile var ultimoPublico: String? = null
        private set

    private var cargaPendiente: Int? = null
    private val finCarga = Runnable { terminarCarga() }

    init {
        // ---- Navegador oculto para Educamos ----
        colocarNavegadores()
        prepararNavegador(lector, { nueva -> abrirVentana(nueva) }, { v -> cerrarVentana(v) })
        lector.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) { terminarCarga() }
            override fun onReceivedError(view: WebView, req: WebResourceRequest, error: WebResourceError) {
                if (req.isForMainFrame) terminarCarga()
            }
        }

        // ---- Motor (JavaScript local, servido desde assets) ----
        val cargador = WebViewAssetLoader.Builder().addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(ctx)).build()
        motor.settings.javaScriptEnabled = true
        motor.settings.allowFileAccess = false
        motor.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? = cargador.shouldInterceptRequest(req.url)
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest) = true // el motor no navega a ningún sitio
            override fun onPageFinished(view: WebView, url: String?) {
                listo = true
                cola.forEach { motor.evaluateJavascript(it, null) }
                cola.clear()
            }
        }
        motor.addJavascriptInterface(Host(), "AndroidHost")
        motor.addJavascriptInterface(Nav(), "AndroidNav")
        motor.loadUrl("https://appassets.androidplatform.net/assets/motor/motor.html")
    }

    /** Crea una pantalla virtual privada de 1280 × 900 con densidad de ordenador (null si el móvil no deja). */
    private fun crearPantalla(): Presentation? = try {
        val img = ImageReader.newInstance(ANCHO, ALTO, PixelFormat.RGBA_8888, 2)
        // Lo que se "dibuja" en la pantalla virtual no se usa: se tira para que no se acumule
        img.setOnImageAvailableListener({ r -> try { r.acquireLatestImage()?.close() } catch (e: Exception) { } }, principal)
        val dm = ctx.getSystemService(DisplayManager::class.java)
        val vd = dm.createVirtualDisplay("faltas-smr-lector", ANCHO, ALTO, DisplayMetrics.DENSITY_MEDIUM, img.surface, 0)
        imagenes = img; pantallaVirtual = vd
        Presentation(ctx, vd.display)
    } catch (e: Exception) {
        android.util.Log.w("FaltasSMR", "Sin pantalla virtual: ${e.message}")
        null
    }

    /** Pone el motor y el lector en la pantalla virtual (o, si no hay, les da tamaño de ordenador a mano). */
    private fun colocarNavegadores() {
        val p = presentacion
        if (p != null) {
            try {
                val c = FrameLayout(ctxVistas)
                c.addView(motor, FrameLayout.LayoutParams(ANCHO, ALTO))
                c.addView(lector, FrameLayout.LayoutParams(ANCHO, ALTO))
                p.setContentView(c, ViewGroup.LayoutParams(ANCHO, ALTO))
                caja = c
                p.show()
                lectorEnPantalla = true
                return
            } catch (e: Exception) {
                android.util.Log.w("FaltasSMR", "No se pudo enseñar la pantalla virtual: ${e.message}")
                (motor.parent as? ViewGroup)?.removeAllViews()
            }
        }
        darTamano(lector)
    }

    private fun darTamano(w: WebView) {
        val d = ctx.resources.displayMetrics.density
        val anchoPx = (ANCHO * d).toInt(); val altoPx = (ALTO * d).toInt()
        w.measure(View.MeasureSpec.makeMeasureSpec(anchoPx, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(altoPx, View.MeasureSpec.EXACTLY))
        w.layout(0, 0, anchoPx, altoPx)
    }

    /** Educamos ha abierto una ventana nueva (Seguimiento Educativo): se pone encima, en la pantalla virtual, y se lee en ella. */
    private fun abrirVentana(nueva: WebView) {
        val c = caja
        if (c != null) c.addView(nueva, FrameLayout.LayoutParams(ANCHO, ALTO)) else darTamano(nueva)
        ventanas.add(nueva)
        actual = nueva
    }

    private fun cerrarVentana(v: WebView) {
        if (!ventanas.remove(v)) return
        (v.parent as? ViewGroup)?.removeView(v)
        v.destroy()
        actual = ventanas.lastOrNull() ?: lector
    }

    /** Antes de cada página nueva que pide el motor, se cierran las ventanas que abrió Educamos. */
    private fun cerrarVentanas() {
        ventanas.toList().forEach { cerrarVentana(it) }
        actual = lector
    }

    /**
     * «Enseñar Educamos mientras lee»: la pantalla virtual se dibuja en la superficie que da la pantalla
     * principal (se ve lo mismo que ve el lector). Con null vuelve a dibujarse en la imagen oculta.
     */
    fun verEn(superficie: android.view.Surface?) {
        try { pantallaVirtual?.setSurface(superficie ?: imagenes?.surface) } catch (e: Exception) { }
    }
    val sePuedeVer get() = pantallaVirtual != null

    /** Ejecuta JavaScript en el motor (si aún está cargando, espera). Siempre desde el hilo principal. */
    fun js(codigo: String) = principal.post { if (listo) motor.evaluateJavascript(codigo, null) else cola.add(codigo) }

    fun rpc(id: String, metodo: String, argsJson: String) =
        js("Motor.rpc(${JSONObject.quote(id)}, ${JSONObject.quote(metodo)}, ${JSONObject.quote(argsJson)})")

    fun arrancar(abriendoPantalla: Boolean) = js("Motor.arrancar($abriendoPantalla)")
    fun comprobar() = js("Motor.comprobar(); setTimeout(function () { Motor.tocarSesion(); }, 3000);")
    fun trasLogin(ok: Boolean) = rpc("k-login", "trasLogin", "[$ok]")

    // ---------- Navegador oculto ----------
    private fun responder(id: Int, literal: String) = principal.post {
        motor.evaluateJavascript("__nav($id, $literal)", null)
    }

    private fun terminarCarga() {
        val id = cargaPendiente ?: return
        cargaPendiente = null
        principal.removeCallbacks(finCarga)
        responder(id, "true")
    }

    private val plantillaRecorrer: String by lazy { ctx.assets.open("motor/recorrer.js").bufferedReader().use { it.readText() } }

    private inner class Nav {
        @JavascriptInterface
        fun pedir(id: Int, op: String, arg: String) {
            principal.post {
                when (op) {
                    "cargar" -> {
                        cargaPendiente?.let { responder(it, "true") }
                        cargaPendiente = id
                        principal.removeCallbacks(finCarga)
                        principal.postDelayed(finCarga, 40_000)
                        cerrarVentanas()
                        lector.loadUrl(arg)
                    }
                    "url" -> responder(id, JSONObject.quote(actual.url ?: ""))
                    "ejecutar" -> {
                        var contestado = false
                        val limite = Runnable { if (!contestado) { contestado = true; responder(id, "null") } }
                        principal.postDelayed(limite, 6_000) // si la página se está recargando, puede no contestar
                        actual.evaluateJavascript(plantillaRecorrer.replace("__CODIGO__", JSONObject.quote(arg))) { r ->
                            if (!contestado) { contestado = true; principal.removeCallbacks(limite); responder(id, r ?: "null") }
                        }
                    }
                    "borrar" -> {
                        CookieManager.getInstance().removeAllCookies {
                            CookieManager.getInstance().flush()
                            WebStorage.getInstance().deleteAllData()
                            lector.clearCache(true)
                            responder(id, "true")
                        }
                    }
                    else -> responder(id, "null")
                }
            }
        }
    }

    // ---------- Lo que el motor le pide a Android ----------
    private inner class Host {
        @JavascriptInterface
        fun config(): String = JSONObject()
            .put("urlInicio", URL_INICIO).put("hostSSO", HOST_SSO).put("baseFP", BASE_FP)
            .put("version", BuildConfig.VERSION_NAME + " (Android " + android.os.Build.VERSION.RELEASE + ")")
            .put("lectorEnPantalla", lectorEnPantalla)
            .put("webview", try { androidx.webkit.WebViewCompat.getCurrentWebViewPackage(ctx)?.versionName ?: "" } catch (e: Exception) { "" })
            .toString()

        @JavascriptInterface
        fun leerDatos(): String = try { if (archivoDatos.exists()) archivoDatos.readText() else "" } catch (e: Exception) { "" }

        @JavascriptInterface
        fun guardarDatos(texto: String) {
            synchronized(this@Motor) {
                val tmp = File(ctx.filesDir, "datos.json.tmp")
                tmp.writeText(texto)
                tmp.renameTo(archivoDatos)
            }
            principal.post { CookieManager.getInstance().flush() } // que la sesión de Educamos también quede guardada
        }

        @JavascriptInterface
        fun registrar(msg: String) {
            synchronized(archivoRegistro) {
                try {
                    if (archivoRegistro.exists() && archivoRegistro.length() > 512 * 1024) {
                        archivoRegistro.renameTo(File(ctx.filesDir, "registro.anterior.txt"))
                    }
                    val t = SimpleDateFormat("dd/MM/yyyy, HH:mm:ss", Locale("es", "ES")).format(Date())
                    archivoRegistro.appendText("[$t] $msg\n")
                } catch (e: Exception) { }
            }
        }

        @JavascriptInterface
        fun avisar(titulo: String, texto: String) = Avisos.mostrar(ctx, titulo, texto)

        @JavascriptInterface
        fun enviar(json: String) {
            ultimoPublico = json
            principal.post { alEnviar?.invoke(json) }
        }

        @JavascriptInterface
        fun ocupado(b: Boolean) { ocupado = b }

        @JavascriptInterface
        fun respuesta(id: String, json: String) { principal.post { alResponder?.invoke(id, json) } }

        @JavascriptInterface
        fun cifrar(texto: String): String = Cifrado.cifrar(texto)

        @JavascriptInterface
        fun descifrar(b64: String): String = Cifrado.descifrar(b64)
    }

    /** Las últimas líneas del registro, para compartirlas si algo falla (no tiene faltas ni contraseñas). */
    fun textoRegistro(): String = try {
        val t = if (archivoRegistro.exists()) archivoRegistro.readText() else "Registro vacío."
        if (t.length > 60_000) t.takeLast(60_000) else t
    } catch (e: Exception) { "No se pudo leer el registro." }
}
