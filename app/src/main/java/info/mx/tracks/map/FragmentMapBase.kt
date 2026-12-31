package info.mx.tracks.map

import android.os.Bundle
import android.view.View
import com.androidmapsextensions.GoogleMap
import com.androidmapsextensions.OnMapReadyCallback
import com.androidmapsextensions.SupportMapFragment
import info.mx.tracks.R
import info.mx.tracks.base.FragmentBase
import timber.log.Timber

abstract class FragmentMapBase : FragmentBase() {

    private var mapFragment: SupportMapFragment? = null
    private var pendingMapLoad: Any? = null
    private var mapLoaded = false
    private var cameraIdle = false
    private var mapContentStarted = false
    private var mapContentLoaded = false
    private var pendingMapScreenshotMode = false
    protected var map: GoogleMap? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        mapFragment = childFragmentManager.findFragmentById(R.id.frag_map) as SupportMapFragment?

        if (mapFragment == null) {
            Timber.d("using getFragmentManager")
            mapFragment = parentFragmentManager.findFragmentById(R.id.frag_map) as SupportMapFragment?
        }

    }

    override fun onResume() {
        super.onResume()
        setUpMapIfNeeded()
    }

    private fun setUpMapIfNeeded() {
        if (map != null || pendingMapLoad != null) {
            return
        }
        val fragment = checkNotNull(mapFragment) { "Cannot load map without a SupportMapFragment" }
        val load = Any()
        pendingMapLoad = load
        pendingMapScreenshotMode = MapRenderingMode.screenshotMode
        cameraIdle = false
        mapContentStarted = false
        mapContentLoaded = false
        MapIdlingResource.increment()
        fragment.getExtendedMapAsync(object : OnMapReadyCallback {
            override fun onMapReady(googleMap: GoogleMap) {
                if (pendingMapLoad !== load) {
                    Timber.d("Ignoring map readiness callback for a destroyed view")
                    return
                }
                map = googleMap
                googleMap.setOnMapLoadedCallback(object : GoogleMap.OnMapLoadedCallback {
                    override fun onMapLoaded() {
                        if (pendingMapLoad !== load) {
                            return
                        }
                        mapLoaded = true
                        if (pendingMapScreenshotMode) {
                            startMapContentIfReady(load)
                        } else {
                            mapContentStarted = true
                            this@FragmentMapBase.onMapLoaded()
                        }
                    }
                })
                if (pendingMapScreenshotMode) {
                    googleMap.setOnCameraMoveStartedListener(object : GoogleMap.OnCameraMoveStartedListener {
                        override fun onCameraMoveStarted(reason: Int) {
                            if (pendingMapLoad === load) {
                                cameraIdle = false
                            }
                        }
                    })
                    googleMap.setOnCameraIdleListener(object : GoogleMap.OnCameraIdleListener {
                        override fun onCameraIdle() {
                            if (pendingMapLoad === load) {
                                cameraIdle = true
                                startMapContentIfReady(load)
                                finishMapLoadIfReady()
                            }
                        }
                    })
                }
                setUpMap()
            }
        })
    }

    private fun startMapContentIfReady(load: Any) {
        if (pendingMapLoad === load && mapLoaded && cameraIdle && !mapContentStarted) {
            mapContentStarted = true
            onMapLoaded()
        }
    }

    private fun finishMapLoad() {
        if (pendingMapLoad != null) {
            if (pendingMapScreenshotMode) {
                map?.setOnMapLoadedCallback(object : GoogleMap.OnMapLoadedCallback {
                    override fun onMapLoaded() = Unit
                })
                map?.setOnCameraMoveStartedListener(object : GoogleMap.OnCameraMoveStartedListener {
                    override fun onCameraMoveStarted(reason: Int) = Unit
                })
                map?.setOnCameraIdleListener(object : GoogleMap.OnCameraIdleListener {
                    override fun onCameraIdle() = Unit
                })
            }
            pendingMapLoad = null
            MapIdlingResource.decrement()
        }
    }

    protected fun finishMapContentLoad() {
        if (mapLoaded && mapContentStarted) {
            mapContentLoaded = true
            finishMapLoadIfReady()
        }
    }

    private fun finishMapLoadIfReady() {
        if (mapContentLoaded && (!pendingMapScreenshotMode || cameraIdle)) {
            finishMapLoad()
        }
    }

    override fun onDestroyView() {
        if (pendingMapLoad != null) {
            Timber.w("Cancelling unfinished map load because its view was destroyed")
            finishMapLoad()
        }
        map = null
        mapFragment = null
        mapLoaded = false
        cameraIdle = false
        mapContentStarted = false
        mapContentLoaded = false
        pendingMapScreenshotMode = false
        super.onDestroyView()
    }

    protected abstract fun onMapLoaded()

    protected abstract fun setUpMap()
}
