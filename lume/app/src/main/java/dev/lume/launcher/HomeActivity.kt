package dev.lume.launcher

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.lume.launcher.data.AppRepository
import dev.lume.launcher.data.FavoritesStore
import dev.lume.launcher.model.AppEntry
import dev.lume.launcher.model.Favorites
import dev.lume.launcher.model.sortAll
import dev.lume.launcher.ui.AmbientBackground
import dev.lume.launcher.ui.AppRowAdapter
import dev.lume.launcher.ui.AuroraView
import dev.lume.launcher.ui.BannerLoader
import dev.lume.launcher.ui.IntroSequence
import dev.lume.launcher.ui.Motion

class HomeActivity : Activity() {

    private lateinit var repo: AppRepository
    private lateinit var store: FavoritesStore
    private lateinit var favorites: Favorites
    private lateinit var loader: BannerLoader
    private lateinit var ambient: AmbientBackground
    private var aurora: AuroraView? = null
    private lateinit var favRow: RecyclerView
    private lateinit var allRow: RecyclerView
    private lateinit var favAdapter: AppRowAdapter
    private lateinit var allAdapter: AppRowAdapter
    private lateinit var favEmpty: TextView
    private lateinit var menuScrim: View
    private lateinit var menuPanel: View
    private lateinit var moveHint: View
    private lateinit var content: android.view.ViewGroup
    private lateinit var greeting: TextView
    private lateinit var heroTitle: android.widget.TextSwitcher

    private var installed: List<AppEntry> = emptyList()
    private var menuTarget: AppEntry? = null
    private var movingPkg: String? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val reloadSoon = Runnable { reload() }
    private var skipNextStartReload = false

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            intent.data?.schemeSpecificPart?.let(loader::forget)
            // Instalações disparam rajadas de PACKAGE_CHANGED: recarrega uma vez só.
            handler.removeCallbacks(reloadSoon)
            handler.postDelayed(reloadSoon, 300L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)

        val amber = ContextCompat.getColor(this, R.color.lume_amber)
        repo = AppRepository(this)
        store = FavoritesStore(this)
        favorites = store.load()
        loader = BannerLoader(this, amber)
        ambient = findViewById(R.id.ambient)
        val auroraView = findViewById<AuroraView>(R.id.aurora)
        val gl = (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager)
            .deviceConfigurationInfo.reqGlEsVersion
        if (gl >= 0x30000) {
            aurora = auroraView
        } else {
            // Sem GLES 3: luz ambiente simples desenhada pela CPU.
            (auroraView.parent as android.view.ViewGroup).removeView(auroraView)
            ambient.visibility = View.VISIBLE
        }
        favRow = findViewById(R.id.favRow)
        allRow = findViewById(R.id.allRow)
        favEmpty = findViewById(R.id.favEmpty)
        menuScrim = findViewById(R.id.menuScrim)
        menuPanel = findViewById(R.id.menuPanel)
        moveHint = findViewById(R.id.moveHint)
        content = findViewById(R.id.content)

        greeting = findViewById(R.id.greeting)
        heroTitle = findViewById(R.id.heroTitle)
        setupHeroTitle()
        aurora?.onFailure = {
            // Driver recusou o shader: fica o fundo simples, sem travar o launcher.
            aurora?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
            aurora = null
            ambient.visibility = View.VISIBLE
        }

        favAdapter = AppRowAdapter(true, loader, amber, ::open, ::showMenu, ::onAppFocused)
        allAdapter = AppRowAdapter(false, loader, amber, ::open, ::showMenu, ::onAppFocused)
        setupRow(favRow, favAdapter)
        setupRow(allRow, allAdapter)
        setupShortcuts()
        setupMenu()
        reload()
        skipNextStartReload = true

        if (savedInstanceState == null) playIntro() else focusFirst()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        loader.shutdown()
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        registerReceiver(packageReceiver, filter)
        // Recarrega ao voltar de outro app (algo pode ter mudado); no primeiro start o onCreate já carregou.
        if (skipNextStartReload) skipNextStartReload = false else reload()
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(packageReceiver)
    }

    override fun onResume() {
        super.onResume()
        GuardSetup.ensureEnabled(this)
        aurora?.start()
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        greeting.setText(
            when (hour) {
                in 5..11 -> R.string.greeting_morning
                in 12..17 -> R.string.greeting_afternoon
                else -> R.string.greeting_evening
            },
        )
    }

    /** Nome do item em foco: entra subindo 8 dp com fade (250 ms) e o anterior sai em 150 ms. */
    private fun setupHeroTitle() {
        heroTitle.setFactory {
            TextView(this, null, 0, R.style.Lume_HeroTitle)
        }
        if (!Motion.enabled()) return
        val lift = resources.displayMetrics.density * 8f
        heroTitle.inAnimation = android.view.animation.AnimationSet(true).apply {
            addAnimation(android.view.animation.AlphaAnimation(0f, 1f))
            addAnimation(android.view.animation.TranslateAnimation(0f, 0f, lift, 0f))
            duration = Motion.FOCUS_IN
            interpolator = Motion.SMOOTH_OUT
        }
        heroTitle.outAnimation = android.view.animation.AlphaAnimation(1f, 0f).apply {
            duration = Motion.FOCUS_OUT
        }
    }

    private var heroText: CharSequence? = null

    private fun setHero(text: CharSequence) {
        if (text == heroText) return
        heroText = text
        heroTitle.setText(text)
    }

    override fun onPause() {
        aurora?.stop()
        super.onPause()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Ao sair para outro app, larga as artes do cache; voltam do disco ao reabrir.
        if (level >= TRIM_MEMORY_UI_HIDDEN) loader.clear()
    }

    private fun setAmbient(color: Int) {
        aurora?.setColor(color) ?: ambient.setColor(color)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // Botão Home com o Lume já aberto: fecha menus na hora e volta ao começo dos favoritos.
        menuScrim.animate().cancel()
        menuScrim.visibility = View.GONE
        content.descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
        endMove()
        favRow.scrollToPosition(0)
        focusFirst()
    }

    private fun setupRow(row: RecyclerView, adapter: AppRowAdapter) {
        row.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        row.adapter = adapter
        row.itemAnimator = null
        row.setHasFixedSize(true)
        row.setItemViewCacheSize(12)
    }

    private fun setupShortcuts() {
        findViewById<View>(R.id.shortcutSettings).setOnClickListener {
            // Direto na tela de Configurações do Fire OS: ACTION_SETTINGS passa pela home da Amazon.
            val direct = Intent().setClassName(
                "com.amazon.tv.launcher", "com.amazon.tv.launcher.ui.MainSettingsActivity",
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (packageManager.resolveActivity(direct, 0) != null) startSystemScreen(direct)
            else startSystemScreen(Intent(Settings.ACTION_SETTINGS))
        }
        findViewById<View>(R.id.shortcutWifi).setOnClickListener {
            startSystemScreen(Intent(Settings.ACTION_WIFI_SETTINGS))
        }
        findViewById<View>(R.id.shortcutDownloader).setOnClickListener {
            repo.launchIntent("com.esaba.downloader")?.let(::startSafely)
        }
        val accent = ContextCompat.getColor(this, R.color.lume_amber)
        // Na barra lateral vertical, o botão em foco cresce suavemente sem deslocar o layout.
        listOf(R.id.shortcutSettings, R.id.shortcutWifi, R.id.shortcutDownloader).forEach { id ->
            val button = findViewById<android.view.ViewGroup>(id)
            button.setOnFocusChangeListener { _, has ->
                val scale = if (has) 1.14f else 1f
                if (Motion.enabled()) {
                    button.animate().cancel()
                    button.animate().scaleX(scale).scaleY(scale)
                        .setDuration(if (has) Motion.FOCUS_IN else Motion.FOCUS_OUT)
                        .setInterpolator(Motion.SMOOTH_OUT).start()
                } else {
                    button.scaleX = scale
                    button.scaleY = scale
                }
                if (has) {
                    setAmbient(accent)
                    setHero(button.contentDescription)
                    aurora?.setArt("dock", null)
                }
            }
        }
    }

    private fun setupMenu() {
        findViewById<View>(R.id.menuFavorite).setOnClickListener {
            menuTarget?.let { favorites.toggle(it.pkg); store.save(favorites); refreshRows() }
            hideMenu()
        }
        findViewById<View>(R.id.menuMove).setOnClickListener {
            val target = menuTarget
            hideMenu()
            if (target != null) startMove(target.pkg)
        }
        findViewById<View>(R.id.menuInfo).setOnClickListener {
            menuTarget?.let {
                startSystemScreen(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${it.pkg}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            hideMenu()
        }
    }

    private fun reload() {
        installed = repo.load()
        refreshRows()
    }

    /** Remonta as fileiras com a lista de apps já carregada (sem consultar o sistema). */
    private fun refreshRows() {
        val favs = favorites.resolve(installed)
        val favSet = favs.map { it.pkg }.toSet()
        favAdapter.submit(favs)
        allAdapter.submit(sortAll(installed, setOf(packageName)).filter { it.pkg !in favSet })
        favEmpty.visibility = if (favs.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun playIntro() {
        val rows = listOf<View>(
            heroTitle,
            findViewById(R.id.favSection),
            findViewById(R.id.allSection),
            findViewById(R.id.shortcuts),
        )
        IntroSequence.play(findViewById(R.id.introLine), findViewById(R.id.topBar), rows) {}
        focusFirst()
    }

    private fun focusFirst() {
        if (favAdapter.itemCount > 0) focusCard(favRow, 0)
        else if (allAdapter.itemCount > 0) focusCard(allRow, 0)
        else findViewById<View>(R.id.shortcutSettings).requestFocus()
    }

    /** Rola até [position] e foca o cartão depois do layout (antes dele o holder ainda não existe). */
    private fun focusCard(row: RecyclerView, position: Int) {
        row.scrollToPosition(position)
        val tryFocus = {
            row.findViewHolderForAdapterPosition(position)?.itemView
                ?.findViewById<View>(R.id.card)?.requestFocus()
        }
        if (row.isLaidOut && !row.isLayoutRequested && tryFocus() == true) return
        row.viewTreeObserver.addOnGlobalLayoutListener(object :
            android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                row.viewTreeObserver.removeOnGlobalLayoutListener(this)
                if (tryFocus() != true) findViewById<View>(R.id.shortcutSettings).requestFocus()
            }
        })
    }

    private fun onAppFocused(app: AppEntry, color: Int, art: android.graphics.Bitmap?) {
        setAmbient(color)
        setHero(app.label)
        aurora?.setArt(app.pkg, art)
    }

    /** Abre o app crescendo a partir do cartão (zoom nativo do sistema, sem custo extra). */
    private fun open(app: AppEntry, card: View) {
        if (menuScrim.visibility == View.VISIBLE) return
        if (movingPkg != null) { endMove(); return }
        val intent = repo.launchIntent(app.pkg) ?: return
        val options = android.app.ActivityOptions
            .makeScaleUpAnimation(card, 0, 0, card.width, card.height).toBundle()
        runCatching { startActivity(intent, options) }
    }

    private fun startSafely(intent: Intent) {
        runCatching { startActivity(intent) }
    }

    /** Telas do sistema moram no launcher da Amazon: avisa o guarda do Home para não cobri-las. */
    private fun startSystemScreen(intent: Intent) {
        GuardPolicy.shared.noteSystemScreenOpened(android.os.SystemClock.uptimeMillis())
        startSafely(intent)
    }

    // ---- Menu de segurar OK ----

    private fun showMenu(app: AppEntry, anchor: View) {
        if (movingPkg != null) return
        menuTarget = app
        val isFav = favorites.contains(app.pkg)
        findViewById<TextView>(R.id.menuTitle).text = app.label
        findViewById<TextView>(R.id.menuFavorite).setText(
            if (isFav) R.string.menu_unfavorite else R.string.menu_favorite,
        )
        findViewById<View>(R.id.menuMove).visibility = if (isFav) View.VISIBLE else View.GONE
        // Prende o foco no menu: as fileiras atrás do véu não recebem foco.
        content.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        menuScrim.visibility = View.VISIBLE
        if (Motion.enabled()) {
            menuScrim.alpha = 0f
            menuPanel.scaleX = 0.96f; menuPanel.scaleY = 0.96f
            menuScrim.animate().alpha(1f).setDuration(Motion.PANEL_IN)
                .setInterpolator(Motion.SMOOTH_OUT).start()
            menuPanel.animate().scaleX(1f).scaleY(1f).setDuration(Motion.PANEL_IN)
                .setInterpolator(Motion.SMOOTH_OUT).start()
        } else {
            menuScrim.alpha = 1f
        }
        findViewById<View>(R.id.menuFavorite).requestFocus()
    }

    private fun hideMenu() {
        if (menuScrim.visibility != View.VISIBLE) return
        val target = menuTarget
        content.descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
        val done = {
            menuScrim.visibility = View.GONE
            refocus(target?.pkg)
        }
        if (Motion.enabled()) {
            menuScrim.animate().alpha(0f).setDuration(Motion.PANEL_OUT)
                .setInterpolator(Motion.SMOOTH_OUT).withEndAction(done).start()
        } else done()
    }

    private fun refocus(pkg: String?) {
        if (pkg == null) { focusFirst(); return }
        for ((row, adapter) in listOf(favRow to favAdapter, allRow to allAdapter)) {
            val i = adapter.items.indexOfFirst { it.pkg == pkg }
            if (i >= 0) { focusCard(row, i); return }
        }
        focusFirst()
    }

    // ---- Mover favorito ----

    private fun startMove(pkg: String) {
        movingPkg = pkg
        moveHint.visibility = View.VISIBLE
        refocus(pkg)
    }

    private fun endMove() {
        if (movingPkg == null) return
        val pkg = movingPkg
        movingPkg = null
        moveHint.visibility = View.GONE
        store.save(favorites)
        refocus(pkg)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val pkg = movingPkg
        if (pkg != null && event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    favorites.move(pkg, if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                    refreshRows()
                    refocus(pkg)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> return true
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BACK -> {
                    endMove(); return true
                }
            }
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP &&
            menuScrim.visibility == View.VISIBLE
        ) {
            hideMenu(); return true
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Home não fecha com Voltar")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // Tela inicial: Voltar não fecha o Lume.
    }
}
