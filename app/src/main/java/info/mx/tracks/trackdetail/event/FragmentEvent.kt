package info.mx.tracks.trackdetail.event

import android.annotation.SuppressLint
import android.database.Cursor
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ListView
import android.widget.TextView
import androidx.core.app.NavUtils
import androidx.core.view.MenuProvider
import androidx.cursoradapter.widget.SimpleCursorAdapter
import androidx.lifecycle.Lifecycle
import androidx.loader.app.LoaderManager
import androidx.loader.content.Loader
import com.robotoworks.mechanoid.db.SQuery
import info.mx.tracks.R
import info.mx.tracks.common.FragmentUpDown
import info.mx.core_generated.sqlite.MxInfoDBContract.Events2series
import info.mx.core_generated.sqlite.MxInfoDBContract.Tracks

class FragmentEvent : FragmentUpDown(), LoaderManager.LoaderCallbacks<Cursor> {
    private val projectionEvents = arrayOf(Events2series.EVENT_DATE, Events2series.COMMENT, Events2series.SERIESNAME)
    private val toEvents = intArrayOf(R.id.textDatum, R.id.textKommentar, R.id.textSerie)
    private lateinit var adapter: SimpleCursorAdapter
    private var tracksRestID: Long = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        super.onCreateView(inflater, container, savedInstanceState)
        @SuppressLint("InflateParams") val view = inflater.inflate(R.layout.fragment_list, null)
        // keyboard hide
        requireActivity().window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        val emptyView = view.findViewById<TextView>(R.id.txt_no_entry)
        val listRatings = view.findViewById<ListView>(R.id.listEntries)
        listRatings.emptyView = emptyView
        adapter = SimpleCursorAdapter(
            requireActivity(),
            R.layout.item_event,
            null,
            projectionEvents,
            toEvents,
            0
        )
        adapter.viewBinder = EventsViewBinder()
        listRatings.adapter = adapter
        loaderManager.initLoader(LOADER_EVENTS, arguments, this)

        // Setup menu with modern MenuProvider API
        requireActivity().addMenuProvider(object : MenuProvider {
            override fun onCreateMenu(menu: android.view.Menu, menuInflater: android.view.MenuInflater) {
                // Menu creation handled by activity
            }

            @Deprecated("Retained for legacy Fragment menu dispatch")
    override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
                return when (menuItem.itemId) {
                    android.R.id.home -> {
                        NavUtils.navigateUpFromSameTask(requireActivity())
                        true
                    }

                    else -> false
                }
            }
        }, viewLifecycleOwner, Lifecycle.State.RESUMED)

        return view
    }

    override fun onCreateLoader(id: Int, bundle: Bundle?): Loader<Cursor> {
        val trackId = bundle!!.getLong(RECORD_ID_LOCAL)
        tracksRestID = SQuery.newQuery()
            .expr(Tracks._ID, SQuery.Op.EQ, trackId)
            .firstLong(Tracks.CONTENT_URI, Tracks.REST_ID)

        (adapter.viewBinder as EventsViewBinder).tracksRestID = tracksRestID

        return SQuery.newQuery()
            .expr(Events2series.TRACK_REST_ID, SQuery.Op.EQ, tracksRestID)
            .expr(Events2series.APPROVED, SQuery.Op.NEQ, -11)
            .createSupportLoader(
                Events2series.CONTENT_URI,
                null,
                Events2series.EVENT_DATE + " desc"
            )
    }

    override fun onLoadFinished(loader: Loader<Cursor>, data: Cursor) {
        adapter.swapCursor(data)
    }

    override fun onLoaderReset(loader: Loader<Cursor>) {
        adapter.swapCursor(null)
    }

    override fun fillMask(localId: Long) {
        requireArguments().putLong(RECORD_ID_LOCAL, localId)
        loaderManager.restartLoader(LOADER_EVENTS, arguments, this)
    }

    companion object {
        private const val LOADER_EVENTS = 0
    }
}
