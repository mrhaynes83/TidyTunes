package com.mrhaynes.routeplanner

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay
import java.io.File
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import org.osmdroid.util.GeoPoint as MapPoint

class MainActivity : AppCompatActivity(), StopAdapter.Listener {

    private lateinit var store: StopStore
    private lateinit var geocoding: Geocoding
    private lateinit var roadRouting: RoadRouting
    private lateinit var adapter: StopAdapter
    private lateinit var touchHelper: ItemTouchHelper

    private lateinit var input: EditText
    private lateinit var summary: TextView
    private lateinit var progress: ProgressBar
    private lateinit var homeChip: CompoundButton
    private lateinit var startFromLocation: CompoundButton
    private lateinit var roundTrip: CompoundButton
    private lateinit var farthestFirst: CompoundButton

    private lateinit var mapContainer: FrameLayout
    private lateinit var bottomPanel: LinearLayout

    /** Split screen, or the map or the list on its own. */
    private enum class ViewMode { SPLIT, MAP, LIST }
    private var viewMode = ViewMode.SPLIT

    // Back leaves a full-screen view before it leaves the app.
    private val backToSplit = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = applyViewMode(ViewMode.SPLIT)
    }

    private val saveCsv = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) writeCsvTo(uri)
    }

    // Road results for recent routes, so unchanged routes aren't looked up again.
    private val roadCache = object : LinkedHashMap<String, RoadRouting.Result>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RoadRouting.Result>?) = size > 30
    }
    private var roadJob: Job? = null
    private var roadPendingKey: String? = null
    private var roadFailedKey: String? = null
    private var roadBlocked = false

    private val stops = mutableListOf<Stop>()

    // Recently deleted stops (with where they were), newest last, for Undo.
    private val deletedHistory = ArrayDeque<List<Pair<Int, Stop>>>()
    private lateinit var mapView: MapView
    private var myLocationOverlay: MyLocationNewOverlay? = null
    // Markers and the route line, redrawn whenever the route changes.
    private val routeOverlays = mutableListOf<Overlay>()
    private var lastLocation: GeoPoint? = null
    private var home: Home? = null
    private var busy = false

    private val useMiles = Locale.getDefault().country in setOf("US", "GB", "LR", "MM")

    private val permissionRequest = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { onLocationPermissionResult() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // OpenStreetMap tiles: identify the app, as the free tile servers ask, and cache tiles in app storage.
        Configuration.getInstance().apply {
            load(this@MainActivity, getSharedPreferences("osmdroid", MODE_PRIVATE))
            userAgentValue = "TidyRoutes/${BuildConfig.VERSION_NAME} ($packageName)"
            osmdroidBasePath = File(cacheDir, "osmdroid")
            osmdroidTileCache = File(cacheDir, "osmdroid/tiles")
        }
        setContentView(R.layout.activity_main)

        store = StopStore(this)
        geocoding = Geocoding(this)
        roadRouting = RoadRouting(this)
        stops.addAll(store.load())

        input = findViewById(R.id.input_address)
        summary = findViewById(R.id.summary)
        progress = findViewById(R.id.progress)
        homeChip = findViewById(R.id.chip_home)
        startFromLocation = findViewById(R.id.chip_start_location)
        roundTrip = findViewById(R.id.chip_round_trip)
        farthestFirst = findViewById(R.id.chip_farthest)

        home = store.home
        homeChip.isChecked = store.useHome && home != null
        startFromLocation.isChecked = store.startFromLocation
        roundTrip.isChecked = store.roundTrip
        farthestFirst.isChecked = store.farthestFirst
        updateChipStates()

        homeChip.setOnCheckedChangeListener { _, checked ->
            if (checked && home == null) {
                // No home yet: ask for it, and turn this on once it's saved.
                homeChip.isChecked = false
                showHomeDialog()
                return@setOnCheckedChangeListener
            }
            store.useHome = checked
            updateChipStates()
            refresh(fitMap = true)
        }
        homeChip.setOnLongClickListener {
            showHomeDialog()
            true
        }
        startFromLocation.setOnCheckedChangeListener { _, checked ->
            store.startFromLocation = checked
            if (checked) ensureLocationPermission()
            refresh()
        }
        roundTrip.setOnCheckedChangeListener { _, checked ->
            store.roundTrip = checked
            refresh()
        }
        farthestFirst.setOnCheckedChangeListener { _, checked ->
            store.farthestFirst = checked
        }

        setupList()
        setupMap()

        findViewById<Button>(R.id.btn_add).setOnClickListener { addFromInput() }
        findViewById<Button>(R.id.btn_paste).setOnClickListener { showPasteDialog() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                addFromInput()
                true
            } else {
                false
            }
        }
        findViewById<Button>(R.id.btn_optimize).setOnClickListener { optimizeRoute() }
        findViewById<Button>(R.id.btn_navigate).setOnClickListener { navigate() }

        mapContainer = findViewById(R.id.map_container)
        bottomPanel = findViewById(R.id.bottom_panel)
        onBackPressedDispatcher.addCallback(this, backToSplit)
        applyViewMode(ViewMode.entries.firstOrNull { it.name == store.viewMode } ?: ViewMode.SPLIT)

        ensureLocationPermission()
        refresh(fitMap = true)
    }

    override fun onResume() {
        super.onResume()
        mapView.onResume()
        myLocationOverlay?.enableMyLocation()
    }

    override fun onPause() {
        myLocationOverlay?.disableMyLocation()
        mapView.onPause()
        super.onPause()
    }

    // ---------- Full-screen views ----------

    private fun applyViewMode(mode: ViewMode) {
        viewMode = mode
        store.viewMode = mode.name
        mapContainer.isVisible = mode != ViewMode.LIST

        // Full-screen map keeps only the summary and the Optimize/Navigate buttons below it.
        val panel = bottomPanel.layoutParams as LinearLayout.LayoutParams
        if (mode == ViewMode.MAP) {
            panel.height = LinearLayout.LayoutParams.WRAP_CONTENT
            panel.weight = 0f
        } else {
            panel.height = 0
            panel.weight = if (mode == ViewMode.LIST) 1f else 1.3f
        }
        bottomPanel.layoutParams = panel
        val showList = mode != ViewMode.MAP
        findViewById<View>(R.id.add_row).isVisible = showList
        findViewById<View>(R.id.chip_scroll).isVisible = showList
        findViewById<View>(R.id.stop_list).isVisible = showList

        backToSplit.isEnabled = mode != ViewMode.SPLIT
        invalidateOptionsMenu()
        if (mode != ViewMode.LIST) mapContainer.post { renderMap(fit = true) }
    }

    /** Tapping the active view's button goes back to the split screen. */
    private fun toggleViewMode(mode: ViewMode) =
        applyViewMode(if (viewMode == mode) ViewMode.SPLIT else mode)

    // ---------- Setup ----------

    private fun setupList() {
        val list = findViewById<RecyclerView>(R.id.stop_list)
        adapter = StopAdapter(stops, this)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
        ) {
            override fun onMove(
                rv: RecyclerView,
                from: RecyclerView.ViewHolder,
                to: RecyclerView.ViewHolder,
            ): Boolean {
                val a = from.bindingAdapterPosition
                val b = to.bindingAdapterPosition
                if (a == RecyclerView.NO_POSITION || b == RecyclerView.NO_POSITION) return false
                Collections.swap(stops, a, b)
                adapter.notifyItemMoved(a, b)
                return true
            }

            override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onDeleteClicked(pos)
            }

            override fun clearView(rv: RecyclerView, holder: RecyclerView.ViewHolder) {
                super.clearView(rv, holder)
                // Drag finished: renumber and redraw.
                refresh()
            }
        })
        touchHelper.attachToRecyclerView(list)
    }

    private fun setupMap() {
        mapView = findViewById(R.id.map)
        mapView.setTileSource(TileSourceFactory.MAPNIK)
        mapView.setMultiTouchControls(true)
        mapView.setTilesScaledToDpi(true)
        mapView.zoomController.setVisibility(CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT)
        mapView.controller.setZoom(4.0)
        mapView.controller.setCenter(MapPoint(39.8, -98.6))

        // Long-press the map to add a stop there.
        mapView.overlays.add(
            MapEventsOverlay(object : MapEventsReceiver {
                override fun singleTapConfirmedHelper(p: MapPoint?) = false
                override fun longPressHelper(p: MapPoint?): Boolean {
                    if (p == null) return false
                    addFromMap(GeoPoint(p.latitude, p.longitude))
                    return true
                }
            }),
        )
        mapView.addOnFirstLayoutListener { _, _, _, _, _ -> fitMap() }

        // Credit OpenStreetMap, as its free map and routing data require.
        findViewById<TextView>(R.id.map_credit).setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.openstreetmap.org/copyright")))
        }
    }

    // ---------- Adding stops ----------

    private fun addFromInput() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        hideKeyboard()
        // Several addresses pasted into the box: let the user review them.
        val found = AddressExtractor.extractWithNames(text)
        if (found.size >= 2) {
            input.setText("")
            reviewAndAdd(found)
            return
        }
        if (!geocoding.isAvailable && Geocoding.parseLatLng(text) == null) {
            toast(getString(R.string.geocoder_missing))
            return
        }
        // "Dollar General 651 Windham Rd ..." -> look up the address, keep the name.
        val query = found.firstOrNull()?.address ?: text
        val name = found.firstOrNull()?.name.orEmpty()
        runBusy {
            val result = geocoding.search(query, biasFor(query))
            if (result == null) {
                toast(getString(R.string.address_not_found, text))
            } else {
                addStop(result.label, result.point, name)
                input.setText("")
            }
        }
    }

    /** Addresses without a city are looked up near the route's area first. */
    private fun biasFor(address: String, placed: List<GeoPoint> = emptyList()): GeoPoint? =
        if (AddressExtractor.hasLocality(address)) null else areaHint(placed)

    /** Middle of the stops just added, else of the existing stops, else the phone or home. */
    private fun areaHint(placed: List<GeoPoint>): GeoPoint? {
        val points = placed.ifEmpty { stops.map { it.point } }
        if (points.isNotEmpty()) {
            return GeoPoint(points.sumOf { it.lat } / points.size, points.sumOf { it.lng } / points.size)
        }
        return lastLocation ?: home?.point
    }

    private fun addFromMap(point: GeoPoint) {
        runBusy {
            addStop(geocoding.describe(point), point)
        }
    }

    private fun addStop(label: String, point: GeoPoint, name: String = "") {
        if (stops.size >= MAX_STOPS) {
            toast(getString(R.string.too_many_stops, MAX_STOPS))
            return
        }
        stops.add(Stop(nextStopId(), label, point.lat, point.lng, name = name))
        adapter.notifyItemInserted(stops.size - 1)
        refresh(fitMap = true)
    }

    /** Paste any text (email, spreadsheet, notes); the addresses in it are picked out. */
    private fun showPasteDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_bulk_add, null)
        val field = view.findViewById<EditText>(R.id.bulk_input)
        clipboardText()?.let {
            field.setText(it)
            field.selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.paste_title)
            .setMessage(R.string.bulk_hint)
            .setView(view)
            .setPositiveButton(R.string.find_addresses) { _, _ -> findAddresses(field.text.toString()) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun clipboardText(): String? {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return null
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(this)?.toString()?.takeIf { it.isNotBlank() }
    }

    private fun findAddresses(text: String) {
        if (text.isBlank()) return
        runBusy {
            val found = AddressFinder.find(this@MainActivity, text)
            if (found.isNotEmpty()) {
                reviewAndAdd(found)
                return@runBusy
            }
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { AddressExtractor.Found(it) }
            AlertDialog.Builder(this@MainActivity)
                .setTitle(R.string.none_found_title)
                .setMessage(R.string.none_found_message)
                .setPositiveButton(R.string.use_lines) { _, _ -> reviewAndAdd(lines) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /** Shows the addresses found, all ticked, so the user can drop any before adding. */
    private fun reviewAndAdd(candidates: List<AddressExtractor.Found>) {
        if (candidates.isEmpty()) return
        val room = MAX_STOPS - stops.size
        val items = candidates.take(maxOf(room, 0))
        if (items.isEmpty()) {
            toast(getString(R.string.too_many_stops, MAX_STOPS))
            return
        }
        val checked = BooleanArray(items.size) { true }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.found_title, items.size))
            .setMultiChoiceItems(
                items.map { if (it.name.isBlank()) it.address else "${it.name} – ${it.address}" }.toTypedArray(),
                checked,
            ) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton(R.string.add_selected) { _, _ ->
                addMany(items.filterIndexed { i, _ -> checked[i] })
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun addMany(addresses: List<AddressExtractor.Found>) {
        if (addresses.isEmpty()) return
        runBusy {
            val failed = mutableListOf<String>()
            val placed = mutableListOf<GeoPoint>()
            // Addresses with a town go first, so ones without can be found near them.
            val (withTown, withoutTown) = addresses.partition { AddressExtractor.hasLocality(it.address) }
            (withTown + withoutTown).forEachIndexed { i, found ->
                summary.text = getString(R.string.finding_progress, i + 1, addresses.size)
                val result = geocoding.search(found.address, biasFor(found.address, placed))
                if (result == null) {
                    failed.add(if (found.name.isBlank()) found.address else "${found.name} – ${found.address}")
                } else {
                    addStop(result.label, result.point, found.name)
                    placed.add(result.point)
                }
            }
            refresh(fitMap = true)
            if (failed.isNotEmpty()) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(getString(R.string.bulk_failed_title, failed.size))
                    .setMessage(failed.joinToString("\n"))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    // ---------- Optimizing ----------

    private fun optimizeRoute() {
        val completed = stops.filter { it.done }
        val pending = stops.filter { !it.done }
        if (pending.size < 2) {
            toast(getString(R.string.need_two_stops))
            return
        }
        runBusy {
            val homePoint = home?.point?.takeIf { usingHome }
            val wantsLocation = homePoint == null && startFromLocation.isChecked
            val location = if (wantsLocation) currentLocation() else null
            if (wantsLocation && location == null) {
                toast(getString(R.string.no_location_fallback))
            }
            val base = homePoint ?: location
            // With no home or location, the first pending stop stays first and is the start.
            val fixedFirst: Stop? = if (base == null) pending.first() else null
            val toOrder = if (fixedFirst != null) pending.drop(1) else pending
            val origin: GeoPoint = base ?: pending.first().point

            // Pinned stops keep their number: work out their place among the stops being ordered.
            val leading = completed.size + (if (fixedFirst != null) 1 else 0)
            val pins = toOrder.withIndex()
                .filter { it.value.pinned }
                .associate { (i, stop) -> i to stops.indexOf(stop) - leading }

            // Road distances between every pair of points, from the free routing
            // service; straight-line ones if it can't be reached.
            val points = listOf(origin) + toOrder.map { it.point }
            val roadDistances = if (roadBlocked) null else when (val m = roadRouting.distanceMatrix(points)) {
                is RoadRouting.MatrixOutcome.Ok -> m.meters
                is RoadRouting.MatrixOutcome.Failed -> {
                    onRoadProblem(m.problem)
                    null
                }
            }
            val distances = roadDistances ?: RouteOptimizer.matrix(points)
            val order = withContext(Dispatchers.Default) {
                RouteOptimizer.planMatrix(distances, returnsToStart, farthestFirst.isChecked, pins)
            }
            val ordered = order.map { toOrder[it] }

            stops.clear()
            stops.addAll(completed + listOfNotNull(fixedFirst) + ordered)
            adapter.notifyDataSetChanged()
            refresh(fitMap = true)
            toast(getString(if (roadDistances != null) R.string.optimized_by_road else R.string.optimized_straight))
        }
    }

    /** The route still to drive, in order: start, stops not done, and the end if returning. */
    private fun currentRoute(): List<GeoPoint> {
        val pending = stops.filter { !it.done }.map { it.point }
        if (pending.isEmpty()) return emptyList()
        val start = startPoint()
        val path = if (start != null) listOf(start) + pending else pending
        return if (returnsToStart && path.size > 1) path + path.first() else path
    }

    /** Looks up road miles for the current route, if they aren't known yet. */
    private fun requestRoadMiles() {
        if (roadBlocked) return
        val route = currentRoute()
        if (route.size < 2) return
        val key = RoadMath.routeKey(route)
        if (roadCache.containsKey(key) || key == roadFailedKey || key == roadPendingKey) return

        roadJob?.cancel()
        roadPendingKey = key
        updateSummary()
        roadJob = lifecycleScope.launch {
            delay(800) // wait for quick edits to settle
            when (val outcome = roadRouting.route(route)) {
                is RoadRouting.Outcome.Ok -> roadCache[key] = outcome.result
                is RoadRouting.Outcome.Failed -> {
                    roadFailedKey = key
                    onRoadProblem(outcome.problem)
                }
            }
            if (roadPendingKey == key) roadPendingKey = null
            updateSummary()
            renderMap(fit = false)
        }
    }

    private fun onRoadProblem(problem: RoadRouting.Problem) {
        when (problem) {
            RoadRouting.Problem.DAILY_LIMIT -> {
                roadBlocked = true
                toast(getString(R.string.road_limit_reached))
            }
            // Offline or a passing error: try again on the next change.
            RoadRouting.Problem.NETWORK, RoadRouting.Problem.NO_ROUTE -> Unit
        }
    }

    // ---------- Navigation ----------

    private fun navigate() {
        val pendingIndexes = stops.indices.filter { !stops[it].done }
        if (pendingIndexes.isEmpty()) {
            toast(getString(R.string.nothing_to_navigate))
            return
        }
        val destinations = pendingIndexes.map { stops[it].point }.toMutableList()
        routeStart()?.takeIf { returnsToStart }?.let { destinations.add(it) }

        // Origin is left empty so Google Maps starts from where the phone is now.
        val parts = MapsLinks.parts(null, destinations)
        if (parts.size == 1) {
            openMaps(parts[0].url)
            return
        }
        val labels = parts.mapIndexed { i, part ->
            val first = stopNumberLabel(pendingIndexes, part.fromIndex)
            val last = stopNumberLabel(pendingIndexes, part.toIndex)
            getString(R.string.nav_part, i + 1, first, last)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.nav_parts_title)
            .setItems(labels) { _, which -> openMaps(parts[which].url) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun stopNumberLabel(pendingIndexes: List<Int>, destIndex: Int): String =
        if (destIndex < pendingIndexes.size) (pendingIndexes[destIndex] + 1).toString()
        else getString(if (usingHome) R.string.home_label else R.string.start_label)

    private val usingHome: Boolean get() = homeChip.isChecked && home != null

    /** Home always means a round trip; otherwise it's the "Return to start" setting. */
    private val returnsToStart: Boolean get() = usingHome || roundTrip.isChecked

    /** Where the route begins: home, the phone's location, or the first stop. */
    private fun routeStart(): GeoPoint? = when {
        usingHome -> home?.point
        startFromLocation.isChecked -> lastLocation ?: stops.firstOrNull()?.point
        else -> stops.firstOrNull()?.point
    }

    /** Start point drawn on the map and used for distances, or null to start at the first stop. */
    private fun startPoint(): GeoPoint? = when {
        usingHome -> home?.point
        startFromLocation.isChecked -> lastLocation
        else -> null
    }

    // ---------- Home ----------

    private fun updateChipStates() {
        // Home sets both the start and the end, so these two don't apply.
        startFromLocation.isEnabled = !usingHome
        roundTrip.isEnabled = !usingHome
    }

    private fun showHomeDialog() {
        val density = resources.displayMetrics.density
        val field = EditText(this).apply {
            hint = getString(R.string.home_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS
            isSingleLine = true
            setText(home?.label.orEmpty())
        }
        val container = FrameLayout(this).apply {
            val side = (20 * density).toInt()
            setPadding(side, (8 * density).toInt(), side, 0)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.home_title)
            .setMessage(R.string.home_message)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ -> saveHomeFromText(field.text.toString()) }
            .setNeutralButton(R.string.use_my_location) { _, _ -> saveHomeFromLocation() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun saveHomeFromText(text: String) {
        val query = text.trim()
        if (query.isEmpty()) return
        runBusy {
            val result = geocoding.search(query, biasFor(query))
            if (result == null) {
                toast(getString(R.string.address_not_found, query))
            } else {
                setHome(Home(result.label, result.point.lat, result.point.lng))
            }
        }
    }

    private fun saveHomeFromLocation() {
        if (!hasLocationPermission()) {
            ensureLocationPermission()
            toast(getString(R.string.no_location))
            return
        }
        runBusy {
            val location = currentLocation()
            if (location == null) {
                toast(getString(R.string.no_location))
            } else {
                setHome(Home(geocoding.describe(location), location.lat, location.lng))
            }
        }
    }

    private fun setHome(newHome: Home) {
        home = newHome
        store.home = newHome
        if (homeChip.isChecked) {
            refresh(fitMap = true)
        } else {
            homeChip.isChecked = true // listener saves the setting and redraws
        }
        updateChipStates()
        toast(getString(R.string.home_saved, newHome.label))
    }

    private fun openMaps(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(MAPS_PACKAGE)
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            // Google Maps app not installed: open in the browser instead.
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    // ---------- List callbacks ----------

    override fun onStopClicked(position: Int) {
        val stop = stops[position]
        val toggle = if (stop.done) R.string.mark_not_done else R.string.mark_done
        val pin = if (stop.pinned) getString(R.string.unpin_stop) else getString(R.string.pin_stop, position + 1)
        val options = arrayOf(
            getString(R.string.navigate_here),
            getString(R.string.show_on_map),
            getString(R.string.edit_name),
            pin,
            getString(toggle),
            getString(R.string.delete),
        )
        AlertDialog.Builder(this)
            .setTitle("${position + 1}. ${stop.title}")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> navigateTo(stop)
                    1 -> showOnMap(stop)
                    2 -> editName(position)
                    3 -> togglePin(position)
                    4 -> onDoneChanged(position, !stop.done)
                    5 -> onDeleteClicked(position)
                }
            }
            .show()
    }

    /** Lets the user give a stop a name, such as the shop it's for. */
    private fun editName(position: Int) {
        val stop = stops.getOrNull(position) ?: return
        val density = resources.displayMetrics.density
        val field = EditText(this).apply {
            hint = getString(R.string.name_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            isSingleLine = true
            setText(stop.name)
            setSelection(text.length)
        }
        val container = FrameLayout(this).apply {
            val side = (20 * density).toInt()
            setPadding(side, (8 * density).toInt(), side, 0)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.name_title)
            .setMessage(stop.label)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                val index = stops.indexOfFirst { it.id == stop.id }
                if (index >= 0) {
                    stops[index] = stops[index].copy(name = field.text.toString().trim())
                    adapter.notifyItemChanged(index)
                    refresh()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Pinned stops keep their number when the route is optimized. */
    private fun togglePin(position: Int) {
        if (position !in stops.indices) return
        val pinned = !stops[position].pinned
        stops[position] = stops[position].copy(pinned = pinned)
        adapter.notifyItemChanged(position)
        refresh()
        toast(if (pinned) getString(R.string.pinned_toast, position + 1) else getString(R.string.unpinned_toast))
    }

    private fun showOnMap(stop: Stop) {
        if (viewMode == ViewMode.LIST) applyViewMode(ViewMode.SPLIT)
        mapContainer.post {
            mapView.controller.setZoom(17.0)
            mapView.controller.animateTo(MapPoint(stop.lat, stop.lng))
        }
    }

    private fun navigateTo(stop: Stop) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(MapsLinks.navigateToUri(stop.point)))
            .setPackage(MAPS_PACKAGE)
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            openMaps(MapsLinks.directionsUrl(null, emptyList(), stop.point))
        }
    }

    override fun onDoneChanged(position: Int, done: Boolean) {
        if (position !in stops.indices || stops[position].done == done) return
        stops[position] = stops[position].copy(done = done)
        adapter.notifyItemChanged(position)
        refresh()
    }

    override fun onDeleteClicked(position: Int) {
        if (position !in stops.indices) return
        val removed = stops.removeAt(position)
        adapter.notifyItemRemoved(position)
        adapter.notifyItemRangeChanged(position, stops.size - position)
        refresh()
        rememberDeleted(listOf(position to removed), getString(R.string.stop_deleted, removed.title))
    }

    // ---------- Undo deleted stops ----------

    /** Keeps deleted stops so Undo can put them back, and offers Undo right away. */
    private fun rememberDeleted(entries: List<Pair<Int, Stop>>, message: String) {
        if (entries.isEmpty()) return
        deletedHistory.addLast(entries)
        while (deletedHistory.size > MAX_UNDO) deletedHistory.removeFirst()
        invalidateOptionsMenu()
        Snackbar.make(findViewById(android.R.id.content), message, Snackbar.LENGTH_LONG)
            .setAnchorView(R.id.btn_navigate)
            .setAction(R.string.undo) { undoDelete() }
            .show()
    }

    /** Puts the most recently deleted stop(s) back where they were. */
    private fun undoDelete() {
        val entries = deletedHistory.removeLastOrNull() ?: return
        for ((index, stop) in entries.sortedBy { it.first }) {
            // A stop added since the delete may have taken this id.
            val restored = if (stops.any { it.id == stop.id }) stop.copy(id = nextStopId()) else stop
            stops.add(index.coerceIn(0, stops.size), restored)
        }
        adapter.notifyDataSetChanged()
        refresh(fitMap = true)
        invalidateOptionsMenu()
        toast(getString(R.string.stops_restored))
    }

    private fun nextStopId(): Long = (stops.maxOfOrNull { it.id } ?: 0L) + 1

    override fun onStartDrag(holder: RecyclerView.ViewHolder) = touchHelper.startDrag(holder)

    // ---------- Menu ----------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(R.id.action_undo)?.isVisible = deletedHistory.isNotEmpty()
        // The active full-screen button turns into "back to map and list".
        menu.findItem(R.id.action_map_view)?.apply {
            val active = viewMode == ViewMode.MAP
            setIcon(if (active) R.drawable.ic_split else R.drawable.ic_map)
            setTitle(if (active) R.string.view_split else R.string.view_map)
        }
        menu.findItem(R.id.action_list_view)?.apply {
            val active = viewMode == ViewMode.LIST
            setIcon(if (active) R.drawable.ic_split else R.drawable.ic_list)
            setTitle(if (active) R.string.view_split else R.string.view_list)
        }
        return super.onPrepareOptionsMenu(menu)
    }

    @SuppressLint("NotifyDataSetChanged")
    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_undo -> undoDelete()
            R.id.action_map_view -> toggleViewMode(ViewMode.MAP)
            R.id.action_list_view -> toggleViewMode(ViewMode.LIST)
            R.id.action_export -> showExportDialog()
            R.id.action_bulk_add -> showPasteDialog()
            R.id.action_set_home -> showHomeDialog()
            R.id.action_reverse -> {
                stops.reverse()
                adapter.notifyDataSetChanged()
                refresh(fitMap = true)
            }
            R.id.action_reset_done -> {
                stops.replaceAll { it.copy(done = false) }
                adapter.notifyDataSetChanged()
                refresh()
            }
            R.id.action_clear_done -> {
                val removed = stops.withIndex().filter { it.value.done }.map { it.index to it.value }
                stops.removeAll { it.done }
                adapter.notifyDataSetChanged()
                refresh(fitMap = true)
                rememberDeleted(removed, getString(R.string.stops_deleted, removed.size))
            }
            R.id.action_clear_all -> AlertDialog.Builder(this)
                .setMessage(R.string.confirm_clear)
                .setPositiveButton(R.string.clear) { _, _ ->
                    val removed = stops.withIndex().map { it.index to it.value }
                    stops.clear()
                    adapter.notifyDataSetChanged()
                    refresh()
                    rememberDeleted(removed, getString(R.string.stops_deleted, removed.size))
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    // ---------- Export ----------

    private fun showExportDialog() {
        if (stops.isEmpty()) {
            toast(getString(R.string.nothing_to_export))
            return
        }
        val options = arrayOf(
            getString(R.string.export_text),
            getString(R.string.export_csv_share),
            getString(R.string.export_csv_save),
            getString(R.string.export_copy),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.export_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> shareText()
                    1 -> shareCsv()
                    2 -> saveCsv.launch(exportFileName())
                    3 -> copyText()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun exportSubject(): String =
        getString(R.string.export_heading, DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date()))

    private fun exportFileName(): String =
        "TidyRoutes-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ".csv"

    private fun exportRows() =
        stops.mapIndexed { i, stop -> RouteExport.Row(i + 1, stop.label, stop.point, stop.done, stop.name) }

    /** Home is listed as the start and end when the route uses it. */
    private fun exportHome(): RouteExport.Place? =
        home?.takeIf { usingHome }?.let { RouteExport.Place(getString(R.string.home_label), it.label, it.point) }

    private fun exportText(): String {
        // Links start at home when the route does; otherwise wherever the reader is.
        val pendingIndexes = stops.indices.filter { !stops[it].done }
        val destinations = pendingIndexes.map { stops[it].point }.toMutableList()
        routeStart()?.takeIf { returnsToStart && pendingIndexes.isNotEmpty() }?.let { destinations.add(it) }
        val parts = MapsLinks.parts(home?.point?.takeIf { usingHome }, destinations)
        val links = parts.mapIndexed { i, part ->
            val title = if (parts.size == 1) {
                getString(R.string.export_maps_link)
            } else {
                getString(
                    R.string.export_maps_part,
                    i + 1,
                    stopNumberLabel(pendingIndexes, part.fromIndex),
                    stopNumberLabel(pendingIndexes, part.toIndex),
                )
            }
            RouteExport.Link(title, part.url)
        }
        return RouteExport.text(
            heading = listOf(exportSubject(), summary.text.toString()),
            rows = exportRows(),
            start = exportHome(),
            end = exportHome(),
            links = links,
        )
    }

    private fun exportCsv(): String = RouteExport.csv(exportRows(), exportHome(), exportHome())

    private fun shareText() {
        val intent = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, exportSubject())
            .putExtra(Intent.EXTRA_TEXT, exportText())
        startActivity(Intent.createChooser(intent, getString(R.string.export_title)))
    }

    private fun shareCsv() {
        try {
            val dir = File(cacheDir, "exports").apply { mkdirs() }
            val file = File(dir, exportFileName())
            // The byte-order mark helps Excel read accented letters correctly.
            file.writeText("\uFEFF" + exportCsv())
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND)
                .setType("text/csv")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, exportSubject())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = ClipData.newRawUri(file.name, uri)
            startActivity(Intent.createChooser(intent, getString(R.string.export_title)))
        } catch (e: Exception) {
            toast(getString(R.string.export_failed))
        }
    }

    private fun writeCsvTo(uri: Uri) {
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(("\uFEFF" + exportCsv()).toByteArray()) }
                ?: throw IllegalStateException("No output stream")
            toast(getString(R.string.export_saved))
        } catch (e: Exception) {
            toast(getString(R.string.export_failed))
        }
    }

    private fun copyText() {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(exportSubject(), exportText()))
        toast(getString(R.string.export_copied))
    }

    // ---------- Location ----------

    private fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun ensureLocationPermission() {
        if (hasLocationPermission()) {
            onLocationPermissionResult()
        } else {
            permissionRequest.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            )
        }
    }

    private fun onLocationPermissionResult() {
        if (!hasLocationPermission()) return
        enableMyLocationLayer()
        lifecycleScope.launch {
            currentLocation()
            refresh()
        }
    }

    /** Shows the blue "you are here" dot once location is allowed. */
    private fun enableMyLocationLayer() {
        if (!hasLocationPermission() || myLocationOverlay != null) return
        myLocationOverlay = MyLocationNewOverlay(GpsMyLocationProvider(this), mapView).also {
            it.enableMyLocation()
            mapView.overlays.add(1, it)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun currentLocation(): GeoPoint? {
        if (!hasLocationPermission()) return null
        val client = LocationServices.getFusedLocationProviderClient(this)
        val found = withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine { cont ->
                val token = CancellationTokenSource()
                cont.invokeOnCancellation { token.cancel() }
                client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, token.token)
                    .addOnSuccessListener { loc ->
                        if (loc != null) {
                            if (cont.isActive) cont.resume(GeoPoint(loc.latitude, loc.longitude))
                        } else {
                            client.lastLocation
                                .addOnSuccessListener { last ->
                                    if (cont.isActive) cont.resume(last?.let { GeoPoint(it.latitude, it.longitude) })
                                }
                                .addOnFailureListener { if (cont.isActive) cont.resume(null) }
                        }
                    }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
            }
        }
        if (found != null) lastLocation = found
        return found ?: lastLocation
    }

    // ---------- Rendering ----------

    private fun refresh(fitMap: Boolean = false) {
        store.save(stops)
        adapter.notifyItemRangeChanged(0, stops.size)
        updateSummary()
        renderMap(fitMap)
        requestRoadMiles()
    }

    private fun updateSummary() {
        val pending = stops.filter { !it.done }
        if (stops.isEmpty()) {
            summary.text = getString(R.string.empty_hint)
            return
        }
        val route = currentRoute()
        val key = RoadMath.routeKey(route)
        val road = roadCache[key]
        summary.text = when {
            road != null -> getString(
                R.string.summary_road,
                stops.size,
                pending.size,
                formatDistance(road.meters),
                RoadMath.formatDuration(road.seconds),
            )
            route.size > 1 && key == roadPendingKey ->
                getString(R.string.summary_road_loading, stops.size, pending.size)
            // Never show as-the-crow-flies miles; say why road miles are missing instead.
            route.size < 2 -> getString(R.string.summary_counts, stops.size, pending.size)
            roadBlocked -> getString(R.string.summary_road_off, stops.size, pending.size)
            else -> getString(R.string.summary_road_unavailable, stops.size, pending.size)
        }
    }

    private fun renderMap(fit: Boolean) {
        if (!::mapView.isInitialized) return
        mapView.overlays.removeAll(routeOverlays)
        routeOverlays.clear()
        val density = resources.displayMetrics.density

        // Route line first so the markers sit on top. It follows the roads
        // when they're known; otherwise it's a dashed line between stops.
        val route = currentRoute()
        val road = roadCache[RoadMath.routeKey(route)]
        val line = (road?.path ?: route).map { MapPoint(it.lat, it.lng) }
        if (line.size > 1) {
            routeOverlays.add(
                Polyline(mapView).apply {
                    setPoints(line)
                    setInfoWindow(null)
                    outlinePaint.color = ContextCompat.getColor(this@MainActivity, R.color.route_line)
                    outlinePaint.strokeWidth = (if (road != null) 5f else 3f) * density
                    outlinePaint.strokeCap = Paint.Cap.ROUND
                    if (road == null) {
                        outlinePaint.pathEffect = DashPathEffect(floatArrayOf(10 * density, 7 * density), 0f)
                    }
                },
            )
        }

        home?.let {
            routeOverlays.add(
                marker(it.point, "H", ContextCompat.getColor(this, R.color.home_marker), getString(R.string.home_label) + ": " + it.label),
            )
        }
        stops.forEachIndexed { i, stop ->
            val color = when {
                stop.done -> Color.GRAY
                stop.pinned -> ContextCompat.getColor(this, R.color.pinned_marker)
                else -> ContextCompat.getColor(this, R.color.marker)
            }
            val title = "${i + 1}. ${stop.title}" + if (stop.pinned) " (" + getString(R.string.pinned) + ")" else ""
            routeOverlays.add(
                marker(stop.point, (i + 1).toString(), color, title).apply {
                    if (stop.name.isNotBlank()) snippet = stop.label
                },
            )
        }
        mapView.overlays.addAll(routeOverlays)
        mapView.invalidate()
        if (fit) fitMap()
    }

    /** Zooms the map to show every stop and the start. */
    private fun fitMap() {
        if (!::mapView.isInitialized) return
        val points = stops.map { MapPoint(it.lat, it.lng) } +
            listOfNotNull(startPoint()?.let { MapPoint(it.lat, it.lng) })
        mapView.post {
            if (mapView.width == 0 || mapView.height == 0) return@post
            val box = if (points.size > 1) BoundingBox.fromGeoPointsSafe(points) else null
            when {
                points.isEmpty() -> (lastLocation ?: home?.point)?.let {
                    mapView.controller.setZoom(13.0)
                    mapView.controller.setCenter(MapPoint(it.lat, it.lng))
                }
                box == null || (box.latitudeSpan < 0.002 && box.longitudeSpan < 0.002) -> {
                    mapView.controller.setZoom(15.0)
                    mapView.controller.setCenter(points.first())
                }
                else -> mapView.zoomToBoundingBox(box, false, (48 * resources.displayMetrics.density).toInt())
            }
        }
    }

    private fun marker(point: GeoPoint, text: String, color: Int, title: String) = Marker(mapView).apply {
        position = MapPoint(point.lat, point.lng)
        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
        icon = BitmapDrawable(resources, badge(text, color))
        this.title = title
    }

    /** A round coloured badge with white text, used for numbered stops and home. */
    private fun badge(text: String, fillColor: Int): Bitmap {
        val density = resources.displayMetrics.density
        val size = ((if (text.length >= 3) 36 else 30) * density).toInt()
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val center = size / 2f
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor }
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2 * density
        }
        val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            textSize = (if (text.length >= 3) 12 else 13) * density
        }
        canvas.drawCircle(center, center, center - 2 * density, fill)
        canvas.drawCircle(center, center, center - 2 * density, ring)
        canvas.drawText(text, center, center - (label.descent() + label.ascent()) / 2, label)
        return bitmap
    }

    // ---------- Helpers ----------

    private fun formatDistance(meters: Double): String =
        if (useMiles) String.format(Locale.getDefault(), "%.1f mi", meters / 1609.344)
        else String.format(Locale.getDefault(), "%.1f km", meters / 1000)

    /** Runs a task with a spinner, ignoring taps while one is already running. */
    private fun runBusy(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                block()
            } finally {
                busy = false
                progress.visibility = View.GONE
                updateSummary()
            }
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val MAPS_PACKAGE = "com.google.android.apps.maps"
        const val MAX_STOPS = 300
        const val MAX_UNDO = 20
    }
}
