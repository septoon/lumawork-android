package ru.lumastack.lumawork.ui.requests

import android.graphics.Bitmap
import android.graphics.Color as NativeColor
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.*
import org.maplibre.android.style.expressions.Expression.*
import org.maplibre.android.style.layers.*
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import ru.lumastack.lumawork.ui.theme.LocalAppDarkTheme

// Tile bursts use their own bounded connection pool. A stalled stream must not block all visible tiles.
private val mapTransport by lazy {
    ru.lumastack.lumawork.appHttpBuilder()
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 6; maxRequestsPerHost = 4 })
        .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .build()
}

private fun RequestPoint.location() = LatLng(latitude, longitude)
private fun RequestPoint.feature() = Feature.fromGeometry(Point.fromLngLat(longitude, latitude))
private fun collection(features: List<Feature>) = FeatureCollection.fromFeatures(features)

@Composable
private fun markerBitmap(icon: PinIcon?): Bitmap {
    val density = LocalDensity.current
    val painter = icon?.let { rememberVectorPainter(RequestTypeIcons.forType(it.type)) }
    return remember(icon, density, painter) {
        val scale = density.density
        val side = (44 * scale).toInt()
        val bitmap = ImageBitmap(side, side)
        CanvasDrawScope().draw(density, LayoutDirection.Ltr, Canvas(bitmap), Size(side.toFloat(), side.toFloat())) {
            if (icon == null) {
                drawRoundRect(Color.White, Offset(3 * scale, 3 * scale), Size(38 * scale, 38 * scale), CornerRadius(11 * scale))
                drawRoundRect(Color(0xFF5345BC), Offset(5 * scale, 5 * scale), Size(34 * scale, 34 * scale), CornerRadius(9 * scale))
            } else {
                drawCircle(Color.White, 19 * scale)
                drawCircle(closedTypeColor(icon.type), 17 * scale)
            }
            if (painter == null) {
                val outline = Path().apply {
                    moveTo(11 * scale, 16 * scale)
                    lineTo(22 * scale, 11 * scale)
                    lineTo(33 * scale, 16 * scale)
                    lineTo(33 * scale, 28 * scale)
                    lineTo(22 * scale, 33 * scale)
                    lineTo(11 * scale, 28 * scale)
                    close()
                    moveTo(11 * scale, 16 * scale)
                    lineTo(22 * scale, 21 * scale)
                    lineTo(33 * scale, 16 * scale)
                    moveTo(22 * scale, 21 * scale)
                    lineTo(22 * scale, 33 * scale)
                }
                drawPath(outline, Color.White, style = androidx.compose.ui.graphics.drawscope.Stroke(1.8f * scale))
            } else translate(11 * scale, 11 * scale) {
                with(painter) { draw(Size(22 * scale, 22 * scale), colorFilter = ColorFilter.tint(Color.White)) }
            }
            if (icon != null && (icon.urgent || icon.overdue)) {
                drawCircle(Color.White, 8 * scale, Offset(35 * scale, 9 * scale))
                drawCircle(if (icon.overdue) Color(0xFFE32128) else Color(0xFFFF9500), 6 * scale, Offset(35 * scale, 9 * scale))
                drawLine(Color.White, Offset(35 * scale, 5 * scale), Offset(35 * scale, 10 * scale), 2 * scale)
                drawCircle(Color.White, scale, Offset(35 * scale, 12 * scale))
            }
        }
        bitmap.asAndroidBitmap().apply { this.density = (160 * scale).toInt() }
    }
}

@Composable
internal fun RequestMapView(controller: RequestMapController, pins: List<RequestPin>, warehouse: RequestPoint?,
                            onSelect: (List<String>) -> Unit) {
    val context = LocalContext.current
    val dark = LocalAppDarkTheme.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = remember(context) {
        MapLibre.getInstance(context.applicationContext)
        org.maplibre.android.module.http.HttpRequestUtil.setOkHttpClient(mapTransport)
        MapView(context, MapLibreMapOptions.createFromAttributes(context).textureMode(true)).apply {
            onCreate(null)
            addOnDidFailLoadingMapListener { controller.failed = true }
            addOnDidFinishLoadingMapListener { controller.loaded() }
            addOnStyleImageMissingListener { controller.addCountImage(it, resources.displayMetrics.density) }
            getMapAsync { controller.attach(it, this) }
        }
    }
    DisposableEffect(view, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onPause()
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) view.onStop()
            controller.detach()
            view.onDestroy()
        }
    }
    val icons = remember(pins) { pins.map { it.icon }.distinct() }
    val images = icons.associateWith { icon -> key(icon) { markerBitmap(icon) } }
    val box = markerBitmap(null)
    AndroidView(factory = { view }, modifier = Modifier.fillMaxSize(), update = {
        controller.update(dark, pins, warehouse, images, box, onSelect)
    })
}

internal class RequestMapController {
    var failed by mutableStateOf(false)
    private var map: MapLibreMap? = null
    private var view: MapView? = null
    private var points = emptyMap<String, RequestPoint>()
    private val timeout = Runnable { failed = true }

    fun loaded() {
        view?.removeCallbacks(timeout)
        failed = false
    }
    private var dark: Boolean? = null
    private var pins = emptyList<RequestPin>()
    private var warehouse: RequestPoint? = null
    var selected: String? = null
        private set
    private var location: RequestPoint? = null
    private var onSelect: (List<String>) -> Unit = {}
    private var images = emptyMap<PinIcon, Bitmap>()
    private var box: Bitmap? = null
    private var jobs: GeoJsonSource? = null
    private var depot: GeoJsonSource? = null
    private var focus: GeoJsonSource? = null
    private var here: GeoJsonSource? = null
    private var didFit = false
    private val names = mutableMapOf<PinIcon, String>()

    fun addCountImage(name: String, scale: Float) {
        if (!name.startsWith("total-")) return
        val text = name.removePrefix("total-").toIntOrNull()?.toString() ?: return
        val size = (38 * scale).toInt()
        val image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        image.density = (scale * 160).toInt()
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = NativeColor.WHITE
            textSize = (if (text.length > 3) 11f else 14f) * scale
            isFakeBoldText = true
            textAlign = android.graphics.Paint.Align.CENTER
        }
        android.graphics.Canvas(image).drawText(text, size / 2f, (size - paint.ascent() - paint.descent()) / 2, paint)
        map?.style?.addImage(name, image)
    }

    fun attach(target: MapLibreMap, view: MapView) {
        this.view = view
        val density = view.resources.displayMetrics.density
        map = target
        target.uiSettings.isLogoEnabled = false
        target.uiSettings.isAttributionEnabled = false // Always-visible links in RequestsMapScreen.
        target.uiSettings.isCompassEnabled = false
        target.setPrefetchZoomDelta(0)
        target.setMaxZoomPreference(19.9)
        target.addOnMapClickListener { coordinate ->
            val p = target.projection.toScreenLocation(coordinate)
            val w = warehouse?.let { target.projection.toScreenLocation(it.location()) }
            if (w != null && kotlin.math.abs(p.x - w.x) < 22 * density &&
                kotlin.math.abs(p.y - w.y + 41 * density) < 21 * density) {
                onSelect(listOf(WAREHOUSE_ID))
            } else {
                val hits = target.queryRenderedFeatures(p, "groups", "singles")
                val hit = hits.firstOrNull()
                val items = if (hit?.hasProperty("cluster_id") == true)
                    jobs?.getClusterLeaves(hit, pins.size.toLong(), 0)?.features().orEmpty() else hits
                onSelect(items.mapNotNull { it.getStringProperty("job") }.distinct())
            }
            true
        }
        reload()
    }

    fun detach() {
        view?.removeCallbacks(timeout)
        view = null
        map = null
        onSelect = {}
        jobs = null
        depot = null
        focus = null
        here = null
    }

    fun update(dark: Boolean, pins: List<RequestPin>, warehouse: RequestPoint?,
               images: Map<PinIcon, Bitmap>, box: Bitmap, onSelect: (List<String>) -> Unit) {
        val styleChanged = this.dark != dark
        val jobsChanged = this.pins != pins || this.images != images
        val depotChanged = this.warehouse != warehouse
        if (jobsChanged) points = pins.associate { it.id to it.point }
        this.pins = pins
        this.warehouse = warehouse
        this.images = images
        this.box = box
        this.onSelect = onSelect
        this.dark = dark
        if (styleChanged) reload()
        else if (jobs != null) {
            if (jobsChanged) map?.style?.let(::render)
            if (depotChanged) depot?.replace(warehouse)
            if (jobsChanged) focus?.replace(points[selected])
            if (!didFit) fit()
        }
    }

    private fun GeoJsonSource.replace(point: RequestPoint?) = setGeoJson(collection(listOfNotNull(point?.feature())))
    // Keep paging out of the composable that owns the map and the GeoJSON source.
    fun highlight(id: String?) {
        if (selected == id) return
        selected = id
        focus?.replace(points[id])
        val point = (if (id == WAREHOUSE_ID) warehouse else points[id]) ?: return
        val target = map ?: return
        val viewport = view ?: return
        val projected = target.projection.toScreenLocation(point.location())
        val centerY = viewport.height * .38f
        if (projected.y !in viewport.height * .32f..viewport.height * .43f || projected.x !in 0f..viewport.width.toFloat()) {
            projected.y += viewport.height / 2f - centerY
            target.easeCamera(CameraUpdateFactory.newLatLng(target.projection.fromScreenLocation(projected)), 240)
        }
    }

    fun reload() {
        val night = dark ?: return
        val target = map ?: return
        jobs = null
        depot = null
        focus = null
        here = null
        view?.removeCallbacks(timeout)
        view?.postDelayed(timeout, 15_000)
        val url = "asset://request-map/ofm-" + (if (night) "dark" else "liberty") + ".json"
        target.setStyle(url) { style ->
            if (map !== target || dark != night) return@setStyle
            failed = false
            names.clear()
            val source = GeoJsonSource("jobs", collection(emptyList()), GeoJsonOptions()
                .withCluster(true).withClusterRadius(48).withMaxZoom(20).withClusterMaxZoom(19))
            jobs = source
            style.addSource(source)
            style.addLayer(CircleLayer("groups", "jobs").withFilter(has("point_count")).withProperties(
                circleRadius(19f), circleStrokeWidth(2f), circleStrokeColor(NativeColor.WHITE), circleColor(0xFF1268CA.toInt())))
            style.addLayer(SymbolLayer("totals", "jobs").withFilter(has("point_count")).withProperties(
                iconImage(concat(literal("total-"), toString(get("point_count")))), iconAllowOverlap(true)))
            style.addLayer(SymbolLayer("singles", "jobs").withFilter(has("pin")).withProperties(
                iconImage(get("pin")), iconAllowOverlap(true)))
            val warehouseSource = GeoJsonSource("warehouse", collection(emptyList()))
            depot = warehouseSource
            style.addSource(warehouseSource)
            box?.let { style.addImage("warehouse-pin", it) }
            style.addLayer(SymbolLayer("box", "warehouse").withProperties(
                iconImage("warehouse-pin"), iconOffset(arrayOf(0f, -41f)), iconAllowOverlap(true)))
            warehouseSource.replace(warehouse)
            fun circle(id: String, radius: Float, color: Int, stroke: Int): GeoJsonSource {
                val points = GeoJsonSource(id, collection(emptyList()))
                style.addSource(points)
                style.addLayer(CircleLayer("$id-circle", id).withProperties(circleRadius(radius), circleColor(color),
                    circleStrokeColor(stroke), circleStrokeWidth(3f)))
                return points
            }
            focus = circle("focus", 22f, NativeColor.TRANSPARENT, 0xFFFF9500.toInt())
            here = circle("here", 7f, 0xFF1268CA.toInt(), NativeColor.WHITE).also { it.replace(location) }
            render(style)
            focus?.replace(points[selected])
            if (!didFit) fit()
        }
    }

    private fun render(style: Style) {
        for ((icon, image) in images) {
            val name = names.getOrPut(icon) { "job-${names.size}" }
            style.addImage(name, image)
        }
        jobs?.setGeoJson(collection(pins.map { pin ->
            pin.point.feature().apply {
                addStringProperty("job", pin.id)
                addStringProperty("pin", names.getValue(pin.icon))
            }
        }))
    }

    fun fit() {
        val target = map ?: return
        val points = (pins.map { it.point } + listOfNotNull(warehouse)).distinct().map { it.location() }
        if (points.isEmpty()) return
        val viewport = view ?: return
        if (viewport.width == 0 || viewport.height == 0) return
        val scale = viewport.resources.displayMetrics.density
        fun inset(dp: Int, limit: Int) = minOf((dp * scale).toInt(), limit / 3)
        val update = if (points.size == 1) CameraUpdateFactory.newLatLngZoom(points.first(), 16.0)
            else CameraUpdateFactory.newLatLngBounds(LatLngBounds.Builder().includes(points).build(),
                inset(42, viewport.width), inset(180, viewport.height),
                inset(72, viewport.width), inset(64, viewport.height))
        if (didFit) target.animateCamera(update) else target.moveCamera(update)
        didFit = true
    }

    fun center(point: RequestPoint, locate: Boolean = false) {
        if (locate) {
            location = point
            here?.replace(point)
        }
        map?.animateCamera(CameraUpdateFactory.newLatLngZoom(point.location(), if (locate) 16.0 else 17.0))
    }

    fun confirmedCenter(): RequestPoint? {
        val camera = map?.cameraPosition ?: return null
        val center = camera.target ?: return null
        return RequestPoint(center.latitude, center.longitude).takeIf { camera.zoom >= 16 && it.valid }
    }
}
