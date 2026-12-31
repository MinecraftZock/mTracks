package info.mx.tracks.ops

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.OperationApplicationException
import android.content.pm.PackageManager
import android.content.res.Resources.NotFoundException
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import android.provider.Settings.Secure
import android.telephony.TelephonyManager
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.lifecycle.MutableLiveData
import com.google.android.gms.location.LocationServices
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.robotoworks.mechanoid.db.SQuery
import com.robotoworks.mechanoid.db.SQuery.Op
import com.robotoworks.mechanoid.net.Response
import com.robotoworks.mechanoid.net.ServiceException
import com.robotoworks.mechanoid.ops.OperationContext
import com.robotoworks.mechanoid.ops.OperationResult
import com.robotoworks.mechanoid.ops.Ops
import info.hannes.commonlib.TrackingApplication
import info.mx.comlib.retrofit.service.model.TrackR
import info.mx.commonlib.NetworkHelper
import info.mx.core.MxCoreApplication
import info.mx.core.MxCoreApplication.Companion.isAdminOrDebug
import info.mx.core.common.ImportStatusMessage
import info.mx.core.common.LoggingHelper
import info.mx.core.ops.ImportHelper
import info.mx.core.ops.ImportIdlingResource
import info.mx.core.rest.MxInfo
import info.mx.core.util.LocationHelper
import info.mx.core.util.NetworkUtils
import info.mx.core.util.Wait
import info.mx.core.util.checkResponseCodeOk
import info.mx.core_generated.ops.AbstractOpPostImagesOperation
import info.mx.core_generated.ops.AbstractOpSyncFromServerOperation
import info.mx.core_generated.prefs.MxPreferences
import info.mx.core_generated.rest.*
import info.mx.core_generated.sqlite.*
import info.mx.core_generated.sqlite.MxInfoDBContract.*
import info.mx.tracks.MxAccessApplication.Companion.aadhresU
import info.mx.tracks.common.SecHelper
import info.mx.tracks.data.DataManagerApp
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.io.inputstream.ZipInputStream
import net.lingala.zip4j.util.UnzipUtil
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.FileReader
import java.io.IOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit


class OpSyncFromServerOperation : AbstractOpSyncFromServerOperation(), KoinComponent {
    private var lastKnown: Location? = null
    private lateinit var operationContext: OperationContext

    private val dataManagerApp: DataManagerApp by inject()
    private val locationHelper: LocationHelper by inject()

    /**
     * Gets addresses from location using modern API (Android 13+) or legacy API (older versions).
     * This method blocks until addresses are retrieved or timeout occurs.
     */
    private fun getAddressesFromLocation(geocoder: Geocoder, latitude: Double, longitude: Double, @Suppress("SameParameterValue") maxResults: Int): List<Address>? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Modern API (Android 13+)
            val latch = CountDownLatch(1)
            var addresses: List<Address>? = null

            geocoder.getFromLocation(latitude, longitude, maxResults) { result ->
                addresses = result
                latch.countDown()
            }

            // Wait up to 5 seconds for the result
            latch.await(5, TimeUnit.SECONDS)
            addresses
        } else {
            // Legacy API (Android 12 and below)
            @Suppress("DEPRECATION")
            try {
                geocoder.getFromLocation(latitude, longitude, maxResults)
            } catch (e: IOException) {
                Timber.e(e, "Error getting addresses from location")
                null
            }
        }
    }

    override fun onExecute(context: OperationContext, args: Args): OperationResult {
        operationContext = context
        requestLastLocation()

        val webClient = MxCoreApplication.mxInfo
        ImportIdlingResource.increment()
        val diagnostics = ImportIdlingResource.diagnostics
        diagnostics.start()

        try {
            val trackCount = SQuery.newQuery().count(Tracks.CONTENT_URI)
            if (trackCount == 0) {
                diagnostics.updatePhase("importing bundled tracks")
                doImportInitial()
            }

            var countryResult = ""
            if (NetworkHelper.isOnline(context.applicationContext)) {
                diagnostics.updatePhase("uploading track stages and events")
                doHandleTrackStage(context.applicationContext, webClient)
                doPushEvents(webClient)
                diagnostics.updatePhase("downloading tracks")
                var gesImported = 0
                var newImported = doSyncTracksBlock(context, args.updateProvider, gesImported, args.flavor)
                while (newImported > 0) {
                    gesImported += newImported
                    newImported = doSyncTracksBlock(context, args.updateProvider, gesImported, args.flavor)
                }

                if (MxCoreApplication.isAdmin) {
                    doFixMissingCounty(context.applicationContext)
                    doHandleTrackStage(context.applicationContext, webClient)
                }
                diagnostics.updatePhase("building country table")
                countryResult = doBuildCountryTableMechanoid(context.applicationContext)
                imported = 0
                Thread.sleep(4000)

                if (lastKnown != null) {
                    calcDistance(context.applicationContext, lastKnown!!)
                }

                diagnostics.updatePhase("syncing pictures")
                doSyncPictures(context, args.updateProvider)
                imported = 0
                diagnostics.updatePhase("syncing ratings")
                doSyncRatings(context, args.updateProvider)
                imported = 0
                diagnostics.updatePhase("syncing series")
                doSyncSeries(context, args.updateProvider)
                imported = 0
                diagnostics.updatePhase("syncing events")
                doSyncEvents(context, webClient, args.updateProvider)
                diagnostics.updatePhase("finishing sync")
                doPushNetworkErrorsAtOnce(webClient)

                val intentM = AbstractOpPostImagesOperation.newIntent()
                Ops.execute(intentM)

                doCleanFromDecline()

                MxPreferences.instance.edit().putLastSyncTime(System.currentTimeMillis()).apply()
                diagnostics.updatePhase("sync completed")
            } else {
                diagnostics.updatePhase("sync skipped: device reported no network connection")
            }
            LoggingHelper.setMessage("")
            val bundle = Bundle()
            bundle.putString(COUNTRY_RESULT, countryResult)
            ImportIdlingResource.decrement()
            return OperationResult.ok(bundle)
        } catch (e: ServiceException) {
            diagnostics.fail(e)
            Timber.e(e)
            LoggingHelper.setMessage("")
            if (MxCoreApplication.isAdmin) {
                LoggingHelper.setMessage(e.message.toString())
                Toast.makeText(context.applicationContext, e.message, Toast.LENGTH_LONG).show()
            }
            ImportIdlingResource.decrement()
            return OperationResult.error(e)
        } catch (e: Exception) {
            diagnostics.fail(e)
            Timber.e(e)
            LoggingHelper.setMessage("")
            if (MxCoreApplication.isAdmin) {
                LoggingHelper.setMessage(e.message.toString())
                Toast.makeText(context.applicationContext, e.message, Toast.LENGTH_LONG).show()
            }
            LoggingHelper.setMessage("")
            ImportIdlingResource.decrement()
            return OperationResult.error(e)
        }

    }

    private fun doImportInitial() {
        deZip(operationContext.applicationContext)?.let {
            val gson = Gson()
            try {
                LoggingHelper.setMessage("prepare data")
                val trackRS = gson.fromJson<List<TrackR>>(FileReader(it), object : TypeToken<List<TrackR?>?>() {}.type)
                Timber.i("${trackRS.size}")
                var zlrInserted = 0
                val contentValuesTrackList = ArrayList<ContentValues>()
                val opName = "Tracks Init"

                zlrInserted = proceedTracksMechanoid(trackRS, zlrInserted, contentValuesTrackList, opName, 0, true)

                // clean up
                if (zlrInserted > 0) {
                    bulkInsertMechanoid(
                        context = operationContext.applicationContext,
                        contentValuesList = contentValuesTrackList,
                        uri = Tracks.CONTENT_URI,
                        ges = trackRS.size,
                        was = opName,
                        previousImported = 0
                    )
                }
            } catch (e: Exception) {
                ImportIdlingResource.diagnostics.recordError(e)
                Timber.e(e)
            }
        }
    }

    private fun deZip(context: Context): String? {
        var outFilePath: String? = null
        var zipInputStream: ZipInputStream? = null
        var os: FileOutputStream? = null
        try {
            val inputStream = context.assets.open("tracks.zip")
            val zipFileTmp = File(context.cacheDir.toString() + File.separator + "tracks.zip")
            val outputStream = FileOutputStream(zipFileTmp)
            var read: Int
            val bytes = ByteArray(1024)
            while (inputStream.read(bytes).also { read = it } != -1) {
                outputStream.write(bytes, 0, read)
            }
            inputStream.close()
            outputStream.flush()
            outputStream.close()
            val zipFile = ZipFile(zipFileTmp)
            zipFile.setPassword(aadhresU.toCharArray())
            val fileHeaderList = zipFile.fileHeaders
            for (fileHeader in fileHeaderList) {
                if (fileHeader != null) { // Build the output file
                    outFilePath = context.cacheDir.toString() + File.separator + fileHeader.fileName
                    val outFile = File(outFilePath)
                    if (fileHeader.isDirectory) {
                        outFile.mkdirs()
                        continue
                    }
                    outFile.parentFile?.let {
                        if (!it.exists()) {
                            it.mkdirs()
                        }
                    }

                    zipInputStream = zipFile.getInputStream(fileHeader)
                    os = FileOutputStream(outFile)
                    var readLen: Int
                    val buff = ByteArray(1024)
                    // Loop until End of File and write the contents to the output stream
                    while (zipInputStream.read(buff).also { readLen = it } != -1) {
                        os.write(buff, 0, readLen)
                    }
                    // Please have a look into this method for some important comments
                    closeFileHandlers(zipInputStream, os)
                    // To restore File attributes (ex: last modified file time,
                    // read only flag, etc) of the extracted file, a utility
                    // class can be used as shown below
                    UnzipUtil.applyFileAttributes(fileHeader, outFile)
                }
            }
            zipFileTmp.delete()
        } catch (e: IOException) {
            ImportIdlingResource.diagnostics.recordError(e)
            Timber.e(e)
        } finally {
            try {
                closeFileHandlers(zipInputStream, os)
            } catch (e: IOException) {
                Timber.e(e)
            }
        }
        return outFilePath
    }

    @Throws(IOException::class)
    private fun closeFileHandlers(`is`: ZipInputStream?, os: OutputStream?) { // Close output stream
        os?.close()
        // Closing inputstream also checks for CRC of the just extracted
        // file. If CRC check has to be skipped (for ex: to cancel the unzip
        // operation, etc) use method is.close(boolean skipCRCCheck) and set the
        // flag, skipCRCCheck to false
        // NOTE: It is recommended to close outputStream first because Zip4j
        // throws an exception if CRC check fails
        `is`?.close()
    }

    private fun calcDistance(context: Context, location: Location) {
        val recalcTracks = Intent(RECALC_TRACKS)
        recalcTracks.setPackage(context.packageName)
        recalcTracks.putExtra(LOCATION, location)
        recalcTracks.putExtra(SOURCE, "Sync")
        context.sendBroadcast(recalcTracks)
    }

    @Throws(RemoteException::class, OperationApplicationException::class, IOException::class)
    fun doSyncPictures(context: OperationContext, updateProvider: Boolean) {
        val opName = "Pictures"
        val maxCreated = SQuery.newQuery().firstInt(Pictures.CONTENT_URI, "max(" + Pictures.CHANGED + ")")

        try {
            val picturesResponse = dataManagerApp.getPictures(maxCreated.toLong())

            picturesResponse.checkResponseCodeOk()

            LoggingHelper.setMessage("$DOWNLOAD $opName")
            var zlrUpdated = 0
            var zlrInserted = 0
            val opsTracks = ArrayList<ContentProviderOperation>()
            for (pictureR in picturesResponse.body()!!) {
                if (context.isAborted) {
                    return
                }

                zlrUpdated++
                val restId = SQuery.newQuery()
                    .expr(Pictures.REST_ID, Op.EQ, pictureR.id!!)
                    .firstInt(Pictures.CONTENT_URI, Pictures._ID)
                if (restId == 0) { // new entry
                    zlrInserted++
                    val builderTrack = Pictures.newBuilder()

                    builderTrack.setRestId(pictureR.id!!.toLong())
                    builderTrack.setChanged(pictureR.changed!!.toLong())
                    builderTrack.setApproved(pictureR.approved!!.toLong())
                    builderTrack.setComment(pictureR.comment)
                    builderTrack.setDeleted(pictureR.deleted!!.toLong())
                    builderTrack.setTrackRestId(pictureR.trackId!!.toLong())
                    builderTrack.setUsername(pictureR.username)

                    opsTracks.add(builderTrack.toInsertOperationBuilder().build())

                    // bulk insert
                    if (zlrUpdated > BLOCK_SIZE) {
                        zlrUpdated = doApplyBatch(context, opsTracks, picturesResponse.body()!!.size, opName, 0)
                    }
                } else {
                    val recordTrack = PicturesRecord.get(restId.toLong())
                    deleteFile(recordTrack!!.localfile)
                    deleteFile(recordTrack.localthumb)
                    recordTrack.localfile = ""
                    recordTrack.localthumb = ""

                    recordTrack.restId = pictureR.id!!.toLong()
                    recordTrack.changed = pictureR.changed!!.toLong()
                    recordTrack.approved = pictureR.approved!!.toLong()
                    recordTrack.comment = pictureR.comment
                    recordTrack.deleted = pictureR.deleted!!.toLong()
                    recordTrack.trackRestId = pictureR.trackId!!.toLong()
                    recordTrack.username = pictureR.username
                    recordTrack.save(updateProvider)
                }
            }
            // clean up
            if (zlrInserted > 0) {
                doApplyBatch(context, opsTracks, picturesResponse.body()!!.size, opName, 0)
            }
            LoggingHelper.setMessage("") // SyncPictures is also called from pushImages, so we need to clear the message here
            Timber.i("$opName all ${(if (picturesResponse.body() != null) picturesResponse.body()!!.size else 0)} updated: $zlrUpdated")
        } catch (e: Exception) {
            if (ImportIdlingResource.diagnostics.phase == "syncing pictures") {
                ImportIdlingResource.diagnostics.recordError(e)
            }
            if (isAdminOrDebug) {
                Toast.makeText(context.applicationContext, "${this.javaClass.name} ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun doPushNetworkErrorsAtOnce(webClient: MxInfo) {
        val networkErrors = SQuery.newQuery().select<NetworkRecord>(Network.CONTENT_URI)

        val requestList = ArrayList<RESTnetworkError>()
        for (networkError in networkErrors) {
            val requestSingle = RESTnetworkError()
            requestSingle.changed = networkError.created
            requestSingle.reason = networkError.reason
            requestSingle.tracks = networkError.tracks.toInt()
            requestSingle.androidid = TrackingApplication.androidId
            requestList.add(requestSingle)
        }
        val requestNetwork = PostNetworkErrorsRequest(requestList)
        val resultTrack: Response<PostNetworkErrorsResult>
        try {
            resultTrack = webClient.postNetworkErrors(requestNetwork)
            if (resultTrack.responseCode == Response.HTTP_NO_CONTENT) {
                for (networkError in networkErrors) {
                    networkError.delete(false)
                }
            } else {
                Timber.w("Network result code:%s", resultTrack.responseCode)
            }
        } catch (_: ServiceException) {
        }

    }

    private fun doFixMissingCounty(context: Context) {
        val tracks = SQuery.newQuery()
            .expr(Tracks.COUNTRY, Op.EQ, "")
            .select<TracksRecord>(Tracks.CONTENT_URI)
        for (record in tracks) {
            val coder = Geocoder(context)
            try {
                val addresses = getAddressesFromLocation(coder, SecHelper.entcryptXtude(record.latitude), SecHelper.entcryptXtude(record.longitude), 1)
                if (!addresses.isNullOrEmpty()) {
                    val country = addresses[0].countryCode
                    Timber.d("${record.trackname}  country:$country")
                    val stage = TrackstageRecord()
                    stage.trackRestId = record.restId
                    stage.country = country
                    stage.save(false)
                    record.country = country
                    record.save(false)
                }
            } catch (e: IOException) {
                Timber.e(e)
            }
        }
    }

    private fun doCleanFromDecline() {
        // keep the last is required
        val maxCreated = SQuery.newQuery().firstInt(Tracks.CONTENT_URI, "max(" + Tracks.CHANGED + ")")
        val del = SQuery.newQuery().expr(Tracks.APPROVED, Op.EQ, -1)
            .expr(Tracks.CHANGED, Op.NEQ, maxCreated)
            .delete(Tracks.CONTENT_URI, false)
        Timber.d("del approved:%s", del)
        SQuery.newQuery().expr(Trackstage.APPROVED, Op.EQ, -1).delete(Trackstage.CONTENT_URI)
        SQuery.newQuery().expr(Pictures.APPROVED, Op.EQ, -1).delete(Pictures.CONTENT_URI)
        SQuery.newQuery().expr(Ratings.APPROVED, Op.EQ, -1).delete(Ratings.CONTENT_URI)
    }

    @Throws(ServiceException::class)
    private fun doPushEvents(webClient: MxInfo) {
        val eventsNeu = SQuery.newQuery()
            .expr(Events.REST_ID, Op.LTEQ, 0)
            .or()
            .append(Events.REST_ID + " is null")
            .select<EventsRecord>(Events.CONTENT_URI)

        for (eventDB in eventsNeu) {
            val eventREST = RESTevent()
            eventREST.approved = eventDB.approved.toInt()
            eventREST.changed = eventDB.changed.toInt()
            eventREST.comment = eventDB.comment
            eventREST.eventdate = eventDB.eventDate.toInt()
            eventREST.trackId = eventDB.trackRestId.toInt()
            eventREST.androidid = TrackingApplication.androidId
            val request = PostEventRequest(eventREST)
            val res = webClient.postEvent(request)
            val response = res.parse()
            res.checkResponseCodeOk()
            eventDB.restId = response.baseResponse.id.toLong()
            eventDB.changed = 1
            eventDB.save()

        }
    }

    private fun doHandleTrackStage(context: Context, webClient: MxInfo) {
        try {
            doStagesUpdate(webClient) //put
            doStagesPush(context, webClient)
            if (MxCoreApplication.isAdmin) {
                doStagesReceiveNew(webClient)
            }
        } catch (ex: Exception) {
            ImportIdlingResource.diagnostics.recordError(ex)
            Timber.e(ex)
        }

    }

    @Throws(ServiceException::class, NotFoundException::class, InterruptedException::class)
    private fun doStagesUpdate(webClient: MxInfo) {
        // already known on server and updated
        val records = SQuery.newQuery()
            .expr(Trackstage.REST_ID, Op.GT, 0)
            .expr(Trackstage.UPDATED, Op.EQ, 1)
            .select<TrackstageRecord>(Trackstage.CONTENT_URI, Trackstage._ID)
        var i = 0
        for (record in records) {
            i++
            LoggingHelper.setMessage("update:" + i + "/" + records.size)
            val restTrackStage = RESTtrackStage()
            restTrackStage.androidid = record.androidid
            restTrackStage.id = record.restId.toInt()
            if (record.trackRestId > 0) {
                restTrackStage.trackId = record.trackRestId.toInt()
            }
            if (record.trackname != null) {
                restTrackStage.trackname = record.trackname
            }
            if (record.latitude != 0.0) {
                restTrackStage.latitude = record.latitude
            }
            if (record.longitude != 0.0) {
                restTrackStage.longitude = record.longitude
            }
            restTrackStage.country = record.country
            restTrackStage.changed = record.created.toInt().toLong()
            restTrackStage.insLatitude = record.insLatitude
            restTrackStage.insLongitude = record.insLongitude
            restTrackStage.insDistance = record.insDistance.toInt()
            restTrackStage.url = record.url
            restTrackStage.fees = record.fees
            restTrackStage.phone = record.phone
            restTrackStage.notes = record.notes
            restTrackStage.contact = record.contact
            restTrackStage.licence = record.licence
            restTrackStage.kidstrack = record.kidstrack.toInt()
            restTrackStage.openmondays = record.openmondays.toInt()
            restTrackStage.opentuesdays = record.opentuesdays.toInt()
            restTrackStage.openwednesday = record.openwednesday.toInt()
            restTrackStage.openthursday = record.openthursday.toInt()
            restTrackStage.openfriday = record.openfriday.toInt()
            restTrackStage.opensaturday = record.opensaturday.toInt()
            restTrackStage.opensunday = record.opensunday.toInt()
            restTrackStage.hoursmonday = record.hoursmonday
            restTrackStage.hourstuesday = record.hourstuesday
            restTrackStage.hourswednesday = record.hourswednesday
            restTrackStage.hoursthursday = record.hoursthursday
            restTrackStage.hoursfriday = record.hoursfriday
            restTrackStage.hourssaturday = record.hourssaturday
            restTrackStage.hourssunday = record.hourssunday
            restTrackStage.tracklength = record.tracklength.toInt()
            restTrackStage.soiltype = record.soiltype.toInt()
            restTrackStage.camping = record.camping.toInt()
            restTrackStage.shower = record.shower.toInt()
            restTrackStage.cleaning = record.cleaning.toInt()
            restTrackStage.electricity = record.electricity.toInt()
            restTrackStage.supercross = record.supercross.toInt()
            restTrackStage.trackaccess = record.trackaccess
            restTrackStage.facebook = record.facebook

            restTrackStage.adress = record.adress
            restTrackStage.feescamping = record.feescamping
            restTrackStage.daysopen = record.daysopen
            restTrackStage.noiselimit = record.noiselimit
            restTrackStage.campingrvhookups = record.campingRVhookups.toInt()
            restTrackStage.singletrack = record.singleTrack.toInt()
            restTrackStage.mxtrack = record.mxTrack.toInt()
            restTrackStage.a4x4 = record.a4X4.toInt()
            restTrackStage.enduro = record.enduro.toInt()
            restTrackStage.utv = record.utv.toInt()
            restTrackStage.quad = record.quad.toInt()
            restTrackStage.trackstatus = record.trackstatus
            restTrackStage.areatype = record.areatype
            restTrackStage.schwierigkeit = record.schwierigkeit.toInt()
            val request = PutTrackstageRequest(record.restId, restTrackStage)
            val res = webClient.putTrackstage(request)
            res.checkResponseCode(Response.HTTP_NO_CONTENT)
            record.updated = 0
            record.save(false)
            Wait.delay()
        }
        LoggingHelper.setMessage("")
    }

    @Throws(ServiceException::class, NotFoundException::class, InterruptedException::class)
    private fun doStagesPush(context: Context, webClient: MxInfo) {
        @SuppressLint("HardwareIds")
        var androidId = Secure.getString(context.applicationContext.contentResolver, Secure.ANDROID_ID)
        val notPublished = SQuery.newQuery().expr(Trackstage.REST_ID, Op.EQ, 0)
            .or()
            .append(Trackstage.REST_ID + " is null")
        val records = SQuery.newQuery()
            .expr(notPublished)
            .expr(Trackstage.UPDATED, Op.NEQ, 1)
            .select<TrackstageRecord>(Trackstage.CONTENT_URI, Trackstage._ID)
        var i = 0
        for (recordStage in records) {
            i++
            LoggingHelper.setMessage("push:" + i + "/" + records.size)
            val restTrackStage = RESTtrackStage()
            if (MxCoreApplication.isAdmin && recordStage.androidid != null && recordStage.androidid != androidId) {
                androidId = recordStage.androidid
            } else if (MxCoreApplication.isAdmin) {
                androidId = "debug"
            }
            restTrackStage.androidid = androidId
            if (recordStage.trackRestId > 0) {
                restTrackStage.trackId = recordStage.trackRestId.toInt()
            }
            if (recordStage.trackname != null) {
                restTrackStage.trackname = recordStage.trackname
            }
            if (recordStage.latitude != 0.0) {
                restTrackStage.latitude = recordStage.latitude
            }
            if (recordStage.longitude != 0.0) {
                restTrackStage.longitude = recordStage.longitude
            }
            if (recordStage.country == null || recordStage.country == "") {
                if (recordStage.latitude != 0.0) { // probably new entry
                    restTrackStage.country = ImportHelper.getShortCountryCoder(
                        recordStage.latitude,
                        recordStage.longitude, context.applicationContext
                    )
                }
                if (restTrackStage.country == null) {
                    if (recordStage.restId > 0) {
                        val trackId = SQuery.newQuery().expr(Tracks.REST_ID, Op.EQ, recordStage.restId).firstLong(
                            Tracks.CONTENT_URI, Tracks._ID
                        )
                        val origTrack = TracksRecord.get(trackId)
                        if (origTrack != null) {
                            if (origTrack.country == null || origTrack.country == "") {
                                if (origTrack.latitude != 0.0) {
                                    restTrackStage.country = ImportHelper.getShortCountryCoder(
                                        SecHelper.entcryptXtude(origTrack.latitude),
                                        SecHelper.entcryptXtude(origTrack.longitude), context.applicationContext
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                restTrackStage.country = recordStage.country
            }
            restTrackStage.changed = recordStage.created.toInt().toLong()
            restTrackStage.insLatitude = recordStage.insLatitude
            restTrackStage.insLongitude = recordStage.insLongitude
            restTrackStage.insDistance = recordStage.insDistance.toInt()
            restTrackStage.url = recordStage.url
            restTrackStage.fees = recordStage.fees
            restTrackStage.phone = recordStage.phone
            restTrackStage.notes = recordStage.notes
            restTrackStage.contact = recordStage.contact
            restTrackStage.licence = recordStage.licence
            restTrackStage.kidstrack = recordStage.kidstrack.toInt()
            restTrackStage.openmondays = recordStage.openmondays.toInt()
            restTrackStage.opentuesdays = recordStage.opentuesdays.toInt()
            restTrackStage.openwednesday = recordStage.openwednesday.toInt()
            restTrackStage.openthursday = recordStage.openthursday.toInt()
            restTrackStage.openfriday = recordStage.openfriday.toInt()
            restTrackStage.opensaturday = recordStage.opensaturday.toInt()
            restTrackStage.opensunday = recordStage.opensunday.toInt()
            restTrackStage.hoursmonday = recordStage.hoursmonday
            restTrackStage.hourstuesday = recordStage.hourstuesday
            restTrackStage.hourswednesday = recordStage.hourswednesday
            restTrackStage.hoursthursday = recordStage.hoursthursday
            restTrackStage.hoursfriday = recordStage.hoursfriday
            restTrackStage.hourssaturday = recordStage.hourssaturday
            restTrackStage.hourssunday = recordStage.hourssunday
            restTrackStage.tracklength = recordStage.tracklength.toInt()
            restTrackStage.soiltype = recordStage.soiltype.toInt()
            restTrackStage.camping = recordStage.camping.toInt()
            restTrackStage.shower = recordStage.shower.toInt()
            restTrackStage.cleaning = recordStage.cleaning.toInt()
            restTrackStage.electricity = recordStage.electricity.toInt()
            restTrackStage.supercross = recordStage.supercross.toInt()
            restTrackStage.trackaccess = recordStage.trackaccess
            restTrackStage.facebook = recordStage.facebook

            restTrackStage.adress = recordStage.adress
            restTrackStage.feescamping = recordStage.feescamping
            restTrackStage.daysopen = recordStage.daysopen
            restTrackStage.noiselimit = recordStage.noiselimit
            restTrackStage.campingrvhookups = recordStage.campingRVhookups.toInt()
            restTrackStage.singletrack = recordStage.singleTrack.toInt()
            restTrackStage.mxtrack = recordStage.mxTrack.toInt()
            restTrackStage.a4x4 = recordStage.a4X4.toInt()
            restTrackStage.enduro = recordStage.enduro.toInt()
            restTrackStage.utv = recordStage.utv.toInt()
            restTrackStage.quad = recordStage.quad.toInt()
            restTrackStage.trackstatus = recordStage.trackstatus
            restTrackStage.areatype = recordStage.areatype
            restTrackStage.indoor = recordStage.indoor.toInt()
            restTrackStage.schwierigkeit = recordStage.schwierigkeit.toInt()
            val request = PostTrackstageIDRequest(restTrackStage)
            val res = webClient.postTrackstageID(request)
            // res.checkResponseCode(204);
            res.checkResponseCodeOk()
            val resTrackStage = res.parse()
            if (MxCoreApplication.isAdmin) {
                recordStage.restId = resTrackStage.insertResponse.id.toLong()
                recordStage.trackRestId = resTrackStage.insertResponse.trackRestId.toLong()
                recordStage.approved = 1
                recordStage.save(false)
            } else {
                recordStage.delete(false)
            }
            Wait.delay()
        }
        LoggingHelper.setMessage("")
    }

    @Throws(ServiceException::class)
    private fun doStagesReceiveNew(webClient: MxInfo) {
        if (MxCoreApplication.isAdmin) {
            LoggingHelper.setMessage("Stage DOWNLOAD")
            val maxStageID = SQuery.newQuery().firstInt(Trackstage.CONTENT_URI, "max(" + Trackstage.CREATED + ")").toLong()
            val requestChanged = GetTracksStageFromRequest(maxStageID)
            val resChanged = webClient.getTracksStageFrom(requestChanged)
            LoggingHelper.setMessage("Stage parse")
            val resultStages = resChanged.parse()
            resChanged.checkResponseCodeOk()
            var zlr = 0
            for (stageNet in resultStages.resTtrackStages) {
                zlr++
                LoggingHelper.setMessage("Stage " + zlr + "/" + resultStages.resTtrackStages.size)
                var stageRec: TrackstageRecord? = SQuery.newQuery().expr(Trackstage.REST_ID, Op.EQ, stageNet.id)
                    .selectFirst(Trackstage.CONTENT_URI)
                if (stageRec == null) {
                    stageRec = TrackstageRecord()
                }

                //                ContentValues stageContent = stageNet.toContentValues();
                //                SQuery.newQuery()
                //                        .expr(PictureStage.REST_ID, Op.GT, 0)
                //                        .update(PictureStage.CONTENT_URI, valuesImg);
                //                stageRec.
                stageRec.restId = stageNet.id.toLong()
                stageRec.trackRestId = stageNet.trackId.toLong()
                stageRec.androidid = stageNet.androidid
                stageRec.approved = stageNet.approved.toLong()
                stageRec.created = stageNet.changed
                stageRec.country = stageNet.country
                stageRec.trackname = stageNet.trackname
                stageRec.longitude = stageNet.longitude
                stageRec.latitude = stageNet.latitude
                stageRec.insLongitude = stageNet.insLongitude
                stageRec.insLatitude = stageNet.insLatitude
                stageRec.insDistance = stageNet.insDistance.toLong()
                stageRec.url = stageNet.url
                stageRec.phone = stageNet.phone
                stageRec.notes = stageNet.notes
                stageRec.contact = stageNet.contact
                stageRec.licence = stageNet.licence
                stageRec.kidstrack = stageNet.kidstrack.toLong()
                stageRec.openmondays = stageNet.openmondays.toLong()
                stageRec.opentuesdays = stageNet.opentuesdays.toLong()
                stageRec.openwednesday = stageNet.openwednesday.toLong()
                stageRec.openthursday = stageNet.openthursday.toLong()
                stageRec.openfriday = stageNet.openfriday.toLong()
                stageRec.opensaturday = stageNet.opensaturday.toLong()
                stageRec.opensunday = stageNet.opensunday.toLong()
                stageRec.hoursmonday = stageNet.hoursmonday
                stageRec.hourstuesday = stageNet.hourstuesday
                stageRec.hourswednesday = stageNet.hourswednesday
                stageRec.hoursthursday = stageNet.hoursthursday
                stageRec.hoursfriday = stageNet.hoursfriday
                stageRec.hourssaturday = stageNet.hourssaturday
                stageRec.hourssunday = stageNet.hourssunday
                stageRec.tracklength = stageNet.tracklength.toLong()
                stageRec.soiltype = stageNet.soiltype.toLong()
                stageRec.camping = stageNet.camping.toLong()
                stageRec.shower = stageNet.shower.toLong()
                stageRec.cleaning = stageNet.cleaning.toLong()
                stageRec.electricity = stageNet.electricity.toLong()
                stageRec.supercross = stageNet.supercross.toLong()
                stageRec.trackaccess = stageNet.trackaccess
                stageRec.facebook = stageNet.facebook
                stageRec.fees = stageNet.fees
                stageRec.adress = stageNet.adress
                stageRec.feescamping = stageNet.feescamping
                stageRec.daysopen = stageNet.daysopen
                stageRec.noiselimit = stageNet.noiselimit
                // stageRec.setRating (stageNet.getRating ());
                stageRec.campingRVhookups = stageNet.campingrvhookups.toLong()
                stageRec.singleTrack = stageNet.singletrack.toLong()
                stageRec.mxTrack = stageNet.mxtrack.toLong()
                stageRec.a4X4 = stageNet.a4x4.toLong()
                stageRec.enduro = stageNet.enduro.toLong()
                stageRec.utv = stageNet.utv.toLong()
                stageRec.quad = stageNet.quad.toLong()
                stageRec.trackstatus = stageNet.trackstatus
                stageRec.areatype = stageNet.areatype
                stageRec.schwierigkeit = stageNet.schwierigkeit.toLong()
                stageRec.indoor = stageNet.indoor.toLong()
                stageRec.save(false)
            }
            LoggingHelper.setMessage("")
        }
    }

    @SuppressLint("HardwareIds")
    @Throws(Exception::class)
    private fun doSyncTracksBlock(context: OperationContext, updateProvider: Boolean, previousImported: Int, flavor: String): Int {
        val opName = "Tracks"
        val ip: String
        var res: Int
        operationContext = context
        try {
            val maxCreated = SQuery.newQuery().firstInt(Tracks.CONTENT_URI, "max(" + Tracks.CHANGED + ")")

            if (maxCreated == 0) {
                LoggingHelper.setMessage("$IMPORT_REC $opName")
            }
            var androidId = ""
            if (MxCoreApplication.isEmulator) {
                androidId = "Emulator|"
            }
            if (TrackingApplication.isDebug) {
                androidId += "Debug|"
            }
            if (MxCoreApplication.isAdmin) {
                androidId += "Admin|"
            }
            if (MxCoreApplication.isAdmin) {
                androidId += "Admin|"
            }
            ip = NetworkUtils.getIPAddress(true)

            androidId += Secure.getString(context.applicationContext.contentResolver, Secure.ANDROID_ID)
            val tracksResponse = dataManagerApp.getTracks(
                maxCreated,
                androidId,
                TrackingApplication.getVersion(context.applicationContext),
                Build.VERSION.SDK_INT,
                Locale.getDefault().country, flavor, ip
            )

            tracksResponse.checkResponseCodeOk()

            LoggingHelper.setMessage("$IMPORT_REC $opName $previousImported/${(tracksResponse.body()!!.size + previousImported)} ...")

            var zlrInserted = 0
            val contentValuesTrackList = ArrayList<ContentValues>()
            res = tracksResponse.body()!!.size
            zlrInserted = proceedTracksMechanoid(tracksResponse.body()!!, zlrInserted, contentValuesTrackList, opName, previousImported, updateProvider)
            // clean up
            if (zlrInserted > 0) {
                bulkInsertMechanoid(
                    context = context.applicationContext,
                    contentValuesList = contentValuesTrackList,
                    uri = Tracks.CONTENT_URI,
                    ges = tracksResponse.body()!!.size,
                    was = opName,
                    previousImported = previousImported
                )
            }
            Timber.i("$opName from $maxCreated overall ${(if (tracksResponse.body() != null) tracksResponse.body()!!.size else 0)}")

        } catch (e: SocketTimeoutException) {
            ImportIdlingResource.diagnostics.recordError(e)
            Timber.w("${e.javaClass.simpleName} ${e.message}")
            res = 0
        } catch (e: UnknownHostException) {
            ImportIdlingResource.diagnostics.recordError(e)
            Timber.w("${e.javaClass.simpleName} ${e.message}")
            res = 0
        } catch (e: Exception) {
            throw Exception(e.javaClass.toString() + " " + e.message)
        }

        return res
    }

    private fun proceedTracksMechanoid(
        tracksResponse: List<TrackR>,
        zlrInserted: Int,
        contentValuesTrackList: ArrayList<ContentValues>,
        opName: String,
        previousImported: Int,
        updateProvider: Boolean
    ): Int {
        var trackName = ""
        var zlrUpdated = 0
        var zlrInsertedReturn = zlrInserted
        try {
            val initial = SQuery.newQuery().count(Tracks.CONTENT_URI) == 0

            for (trackREST in tracksResponse) {
                if (operationContext.isAborted) {
                    return 0
                }
                trackName = trackREST.id.toString() + ":" + trackREST.trackname
                zlrUpdated++
                var oneDeclinedAtLeast = false

                var restId = 0
                if (!initial) {
                    restId = SQuery.newQuery()
                        .expr(Tracks.REST_ID, Op.EQ, trackREST.id!!)
                        .firstInt(Tracks.CONTENT_URI, Tracks._ID)
                }

                if (restId == 0) { // new record
                    zlrInsertedReturn++
                    if (trackREST.approved == -1) {
                        // wenn der einzige übertragene ein abgelehnter ist, muss man ihn importieren, damit man in keine endlosschleife kommt
                        oneDeclinedAtLeast = true
                    }

                    // skip during initial all approved to speed it up
                    if (trackREST.approved == -1 && initial) {
                        continue
                    }

                    if (trackREST.approved > -1 || oneDeclinedAtLeast) {
                        val builderTrack = Tracks.newBuilder()

                        builderTrack.setRestId(trackREST.id!!.toLong())
                        builderTrack.setChanged(trackREST.changed!!.toLong())
                        builderTrack.setTrackname(trackREST.trackname)
                        builderTrack.setLongitude(SecHelper.cryptXtude(trackREST.longitude!!))
                        builderTrack.setLatitude(SecHelper.cryptXtude(trackREST.latitude!!))
                        builderTrack.setApproved(trackREST.approved!!.toLong())
                        builderTrack.setCountry(trackREST.country)
                        builderTrack.setUrl(SecHelper.encryptB64(trackREST.url))
                        builderTrack.setFacebook(SecHelper.encryptB64(trackREST.facebook))
                        builderTrack.setFees(trackREST.fees)
                        builderTrack.setPhone(SecHelper.encryptB64(trackREST.phone))
                        builderTrack.setNotes(trackREST.notes)
                        builderTrack.setContact(SecHelper.encryptB64(trackREST.contact))
                        builderTrack.setMetatext(trackREST.metatext)
                        builderTrack.setLicence(trackREST.licence)
                        builderTrack.setKidstrack(trackREST.kidstrack!!.toLong())
                        builderTrack.setOpenmondays(trackREST.openmondays!!.toLong())
                        builderTrack.setOpentuesdays(trackREST.opentuesdays!!.toLong())
                        builderTrack.setOpenwednesday(trackREST.openwednesday!!.toLong())
                        builderTrack.setOpenthursday(trackREST.openthursday!!.toLong())
                        builderTrack.setOpenfriday(trackREST.openfriday!!.toLong())
                        builderTrack.setOpensaturday(trackREST.opensaturday!!.toLong())
                        builderTrack.setOpensunday(trackREST.opensunday!!.toLong())
                        builderTrack.setHoursmonday(trackREST.hoursmonday)
                        builderTrack.setHourstuesday(trackREST.hourstuesday)
                        builderTrack.setHourswednesday(trackREST.hourswednesday)
                        builderTrack.setHoursthursday(trackREST.hoursthursday)
                        builderTrack.setHoursfriday(trackREST.hoursfriday)
                        builderTrack.setHourssaturday(trackREST.hourssaturday)
                        builderTrack.setHourssunday(trackREST.hourssunday)
                        builderTrack.setTracklength(trackREST.tracklength!!.toLong())
                        builderTrack.setSoiltype(trackREST.soiltype!!.toLong())
                        builderTrack.setCamping(trackREST.camping!!.toLong())
                        builderTrack.setShower(trackREST.shower!!.toLong())
                        builderTrack.setCleaning(trackREST.cleaning!!.toLong())
                        builderTrack.setElectricity(trackREST.electricity!!.toLong())
                        builderTrack.setSupercross(trackREST.supercross!!.toLong())

                        builderTrack.setFeescamping(trackREST.feescamping)
                        builderTrack.setDaysopen(trackREST.daysopen)
                        builderTrack.setNoiselimit(trackREST.noiselimit)
                        builderTrack.setCampingrvrvhookup(trackREST.campingrvrvhookup!!.toLong())
                        builderTrack.setSingletracks(trackREST.singletracks!!.toLong())
                        builderTrack.setMxtrack(trackREST.mxtrack!!.toLong())
                        builderTrack.setA4x4(trackREST.a4x4!!.toLong())
                        builderTrack.setEnduro(trackREST.enduro!!.toLong())
                        builderTrack.setUtv(trackREST.utv!!.toLong())
                        builderTrack.setQuad(trackREST.quad!!.toLong())
                        builderTrack.setTrackstatus(trackREST.trackstatus)
                        builderTrack.setAreatype(trackREST.areatype)
                        builderTrack.setSchwierigkeit(trackREST.schwierigkeit!!.toLong())
                        builderTrack.setIndoor(trackREST.indoor!!.toLong())

                        if (trackREST.trackaccess != null) {
                            builderTrack.setTrackaccess(trackREST.trackaccess)
                        }
                        builderTrack.setLogoURL(trackREST.logourl)
                        builderTrack.setShowroom(trackREST.showroom!!.toLong())
                        builderTrack.setWorkshop(trackREST.workshop!!.toLong())
                        builderTrack.setValiduntil(trackREST.validuntil!!.toLong())
                        builderTrack.setBrands(trackREST.brands)
                        builderTrack.setAdress(SecHelper.encryptB64(trackREST.adress))
                        if (lastKnown != null) {
                            val locTrack = Location("calc")
                            locTrack.latitude = trackREST.latitude!!
                            locTrack.longitude = trackREST.longitude!!
                            builderTrack.setDistance2location(lastKnown!!.distanceTo(locTrack).toLong())
                        }

                        contentValuesTrackList.add(builderTrack.values)
                    }

                    // bulk insert
                    if (zlrUpdated > BLOCK_SIZE) {
                        zlrUpdated = bulkInsertMechanoid(
                            context = operationContext.applicationContext,
                            contentValuesList = contentValuesTrackList,
                            uri = Tracks.CONTENT_URI,
                            ges = tracksResponse.size,
                            was = opName,
                            previousImported = previousImported
                        )
                    }
                } else {
                    val recordTrack = TracksRecord.get(restId.toLong())
                    recordTrack!!.restId = trackREST.id!!.toLong()
                    recordTrack.changed = trackREST.changed!!.toLong()
                    recordTrack.trackname = trackREST.trackname
                    recordTrack.longitude = SecHelper.cryptXtude(trackREST.longitude!!)
                    recordTrack.latitude = SecHelper.cryptXtude(trackREST.latitude!!)
                    recordTrack.approved = trackREST.approved!!.toLong()
                    recordTrack.country = trackREST.country
                    recordTrack.url = SecHelper.encryptB64(trackREST.url)
                    recordTrack.facebook = SecHelper.encryptB64(trackREST.facebook)
                    recordTrack.fees = trackREST.fees
                    recordTrack.phone = SecHelper.encryptB64(trackREST.phone)
                    recordTrack.notes = trackREST.notes
                    recordTrack.contact = SecHelper.encryptB64(trackREST.contact)
                    recordTrack.metatext = trackREST.metatext
                    recordTrack.licence = trackREST.licence
                    recordTrack.kidstrack = trackREST.kidstrack!!.toLong()
                    recordTrack.openmondays = trackREST.openmondays!!.toLong()
                    recordTrack.opentuesdays = trackREST.opentuesdays!!.toLong()
                    recordTrack.openwednesday = trackREST.openwednesday!!.toLong()
                    recordTrack.openthursday = trackREST.openthursday!!.toLong()
                    recordTrack.openfriday = trackREST.openfriday!!.toLong()
                    recordTrack.opensaturday = trackREST.opensaturday!!.toLong()
                    recordTrack.opensunday = trackREST.opensunday!!.toLong()
                    recordTrack.hoursmonday = trackREST.hoursmonday
                    recordTrack.hourstuesday = trackREST.hourstuesday
                    recordTrack.hourswednesday = trackREST.hourswednesday
                    recordTrack.hoursthursday = trackREST.hoursthursday
                    recordTrack.hoursfriday = trackREST.hoursfriday
                    recordTrack.hourssaturday = trackREST.hourssaturday
                    recordTrack.hourssunday = trackREST.hourssunday
                    recordTrack.tracklength = trackREST.tracklength!!.toLong()
                    recordTrack.soiltype = trackREST.soiltype!!.toLong()
                    recordTrack.camping = trackREST.camping!!.toLong()
                    recordTrack.shower = trackREST.shower!!.toLong()
                    recordTrack.cleaning = trackREST.cleaning!!.toLong()
                    recordTrack.electricity = trackREST.electricity!!.toLong()
                    recordTrack.supercross = trackREST.supercross!!.toLong()
                    if (trackREST.trackaccess != null) {
                        recordTrack.trackaccess = trackREST.trackaccess
                    }
                    recordTrack.logoURL = trackREST.logourl
                    recordTrack.showroom = trackREST.showroom!!.toLong()
                    recordTrack.workshop = trackREST.workshop!!.toLong()
                    recordTrack.validuntil = trackREST.validuntil!!.toLong()
                    recordTrack.brands = trackREST.brands
                    recordTrack.adress = trackREST.adress
                    recordTrack.feescamping = trackREST.feescamping
                    recordTrack.daysopen = trackREST.daysopen
                    recordTrack.noiselimit = trackREST.noiselimit
                    recordTrack.campingrvrvhookup = trackREST.campingrvrvhookup!!.toLong()
                    recordTrack.singletracks = trackREST.singletracks!!.toLong()
                    recordTrack.mxtrack = trackREST.mxtrack!!.toLong()
                    recordTrack.a4x4 = trackREST.a4x4!!.toLong()
                    recordTrack.enduro = trackREST.enduro!!.toLong()
                    recordTrack.utv = trackREST.utv!!.toLong()
                    recordTrack.quad = trackREST.quad!!.toLong()
                    recordTrack.trackstatus = trackREST.trackstatus
                    recordTrack.areatype = trackREST.areatype
                    recordTrack.schwierigkeit = trackREST.schwierigkeit!!.toLong()
                    recordTrack.indoor = trackREST.indoor!!.toLong()

                    if (lastKnown != null) {
                        val locTrack = Location("calc")
                        locTrack.latitude = SecHelper.cryptXtude(trackREST.latitude!!)
                        locTrack.longitude = SecHelper.cryptXtude(trackREST.longitude!!)
                        recordTrack.distance2location = lastKnown!!.distanceTo(locTrack).toLong()
                    }
                    recordTrack.save(updateProvider)
                }
            }
        } catch (e: Exception) {
            throw Exception(e.message + " $trackName")
        }
        return zlrInsertedReturn
    }

    @Throws(Exception::class)
    private fun doSyncRatings(context: OperationContext, updateProvider: Boolean) {
        val opName = "Ratings"
        val maxCreated = SQuery.newQuery()
            .expr(Ratings.REST_ID, Op.NEQ, -1)
            .firstLong(Ratings.CONTENT_URI, "max(" + Ratings.CHANGED + ")")

        val ratingsResponse = dataManagerApp.getRatings(maxCreated / 1000)

        ratingsResponse.checkResponseCodeOk()

        LoggingHelper.setMessage("$DOWNLOAD $opName")
        var zlrUpdated = 0
        var zlrInserted = 0
        val contentValuesRatingsList = ArrayList<ContentValues>()
        for (trackREST in ratingsResponse.body()!!) {
            if (context.isAborted) {
                return
            }

            zlrUpdated++
            val restId = SQuery.newQuery()
                .expr(Ratings.REST_ID, Op.EQ, trackREST.id!!)
                .firstInt(Ratings.CONTENT_URI, Ratings._ID)
            if (restId == 0) { // new entry
                zlrInserted++
                val builderRating = Ratings.newBuilder()

                builderRating.setRestId(trackREST.id!!.toLong())
                builderRating.setChanged(trackREST.changed.toLong() * 1000)
                builderRating.setCountry(trackREST.country)
                builderRating.setDeleted(trackREST.deleted!!.toLong())
                builderRating.setNote(trackREST.note)
                builderRating.setRating(trackREST.rating!!.toLong())
                builderRating.setTrackRestId(trackREST.trackId!!.toLong())
                builderRating.setUsername(trackREST.username)
                builderRating.setApproved(trackREST.approved!!.toLong())
                builderRating.setAndroidid(trackREST.androidid)
                contentValuesRatingsList.add(builderRating.values)

                // bulk insert
                if (zlrUpdated > BLOCK_SIZE) {
                    zlrUpdated = bulkInsertMechanoid(
                        context = context.applicationContext,
                        contentValuesList = contentValuesRatingsList,
                        uri = Ratings.CONTENT_URI,
                        ges = ratingsResponse.body()!!.size,
                        was = opName,
                        previousImported = 0
                    )
                }
            } else {
                val recordTrack = RatingsRecord.get(restId.toLong())
                recordTrack!!.restId = trackREST.id!!.toLong()
                recordTrack.changed = trackREST.changed.toLong() * 1000
                recordTrack.country = trackREST.country
                recordTrack.deleted = trackREST.deleted!!.toLong()
                recordTrack.note = trackREST.note
                recordTrack.rating = trackREST.rating!!.toLong()
                recordTrack.trackRestId = trackREST.trackId!!.toLong()
                recordTrack.username = trackREST.username
                recordTrack.approved = trackREST.approved!!.toLong()
                recordTrack.androidid = trackREST.androidid
                recordTrack.save(updateProvider)
            }
        }
        // clean up
        if (zlrInserted > 0) {
            bulkInsertMechanoid(
                context = context.applicationContext,
                contentValuesList = contentValuesRatingsList,
                uri = Ratings.CONTENT_URI,
                ges = ratingsResponse.body()!!.size,
                was = opName,
                previousImported = 0
            )
        }
        Timber.i("$opName all ${(if (ratingsResponse.body() != null) ratingsResponse.body()!!.size else 0)} updated $zlrUpdated")
    }

    @Throws(RemoteException::class, OperationApplicationException::class, IOException::class)
    private fun doSyncSeries(context: OperationContext, updateProvider: Boolean) {
        val opName = "Series"
        val maxCreated = SQuery.newQuery().firstInt(Series.CONTENT_URI, "max(" + Series.CHANGED + ")")

        val seriesResponse = dataManagerApp.getSeries(maxCreated.toLong())

        seriesResponse.checkResponseCodeOk()

        LoggingHelper.setMessage("$DOWNLOAD $opName")
        var zlrUpdated = 0
        var zlrInserted = 0
        val opsTracks = ArrayList<ContentProviderOperation>()
        for (serieR in seriesResponse.body()!!) {
            if (context.isAborted) {
                return
            }

            zlrUpdated++
            val restId = SQuery.newQuery()
                .expr(Series.REST_ID, Op.EQ, serieR.id!!)
                .firstInt(Series.CONTENT_URI, Series._ID)
            if (restId == 0) { // new entry
                zlrInserted++
                val builderTrack = Series.newBuilder()

                builderTrack.setRestId(serieR.id!!.toLong())
                builderTrack.setChanged(serieR.changed!!.toLong())
                builderTrack.setName(serieR.name)
                builderTrack.setSeriesUrl(serieR.seriesurl)

                opsTracks.add(builderTrack.toInsertOperationBuilder().build())

                // bulk insert
                if (zlrUpdated > BLOCK_SIZE) {
                    zlrUpdated = doApplyBatch(context, opsTracks, seriesResponse.body()!!.size, opName, 0)
                }
            } else {
                val recordTrack = SeriesRecord.get(restId.toLong())
                recordTrack!!.restId = serieR.id!!.toLong()
                recordTrack.changed = serieR.changed!!.toLong()
                recordTrack.name = serieR.name
                recordTrack.seriesUrl = serieR.seriesurl
                recordTrack.save(updateProvider)
            }
        }
        // clean up
        if (zlrInserted > 0) {
            doApplyBatch(context, opsTracks, seriesResponse.body()!!.size, opName, 0)
        }
        Timber.i("$opName all ${(if (seriesResponse.body() != null) seriesResponse.body()!!.size else 0)} updated:$zlrUpdated")
    }

    @Throws(ServiceException::class, RemoteException::class, OperationApplicationException::class)
    private fun doSyncEvents(context: OperationContext, webClient: MxInfo, updateProvider: Boolean) {
        val opName = "Events"
        val maxCreated = SQuery.newQuery().firstInt(Events.CONTENT_URI, "max(" + Events.CHANGED + ")")
        val requestTrack = GetEventsFromRequest(maxCreated.toLong())
        val resultTrack = webClient.getEventsFrom(requestTrack)
        val resTrack = resultTrack.parse()
        resultTrack.checkResponseCodeOk()
        LoggingHelper.setMessage("$DOWNLOAD $opName")
        var zlrUpdated = 0
        var zlrInserted = 0
        val opsTracks = ArrayList<ContentProviderOperation>()
        for (trackREST in resTrack.resTevents) {
            if (context.isAborted) {
                return
            }

            zlrUpdated++
            val dbId = SQuery.newQuery()
                .expr(Events.REST_ID, Op.EQ, trackREST.id)
                .firstInt(Events.CONTENT_URI, Events._ID)
            if (dbId == 0) { // new entry
                zlrInserted++
                val builderTrack = Events.newBuilder()

                builderTrack.setRestId(trackREST.id.toLong())
                builderTrack.setChanged(trackREST.changed.toLong())
                builderTrack.setComment(trackREST.comment)
                builderTrack.setEventDate(trackREST.eventdate.toLong())
                builderTrack.setSeriesRestId(trackREST.serieId.toLong())
                builderTrack.setApproved(trackREST.approved.toLong())
                builderTrack.setTrackRestId(trackREST.trackId.toLong())

                opsTracks.add(builderTrack.toInsertOperationBuilder().build())

                // bulk insert
                if (zlrUpdated > BLOCK_SIZE) {
                    zlrUpdated = doApplyBatch(context, opsTracks, resTrack.resTevents.size, opName, 0)
                }
            } else {
                val recordTrack = EventsRecord.get(dbId.toLong())
                recordTrack!!.restId = trackREST.id.toLong()
                recordTrack.changed = trackREST.changed.toLong()
                recordTrack.comment = trackREST.comment
                recordTrack.eventDate = trackREST.eventdate.toLong()
                recordTrack.seriesRestId = trackREST.serieId.toLong()
                recordTrack.approved = trackREST.approved.toLong()
                recordTrack.trackRestId = trackREST.trackId.toLong()
                recordTrack.save(updateProvider)
            }
        }
        // clean up
        if (zlrInserted > 0) {
            doApplyBatch(context, opsTracks, resTrack.resTevents.size, opName, 0)
        }
        Timber.i("$opName all ${(if (resTrack.resTevents != null) resTrack.resTevents.size else 0)} updated:$zlrUpdated")
    }

    private fun doBuildCountryTableMechanoid(context: Context): String {
        val result = ""
        val deleteCount = SQuery.newQuery().append(
            Country._ID + " in (select " + Countrycount._ID + " from " + AbstractMxInfoDBOpenHelper.Sources.COUNTRYCOUNT + " where " +
                    Countrycount.COUNT + "=0)"
        ).delete(Country.CONTENT_URI)
        Timber.d("Country deleted $deleteCount")

        val countryGroup = SQuery.newQuery().select<CountrysumRecord>(Countrysum.CONTENT_URI, Countrysum._ID)
        for (recordC in countryGroup) {
            val countryExist = SQuery.newQuery()
                .expr(
                    Country.COUNTRY, Op.EQ,
                    if (recordC.country == null || recordC.country == "") "\"\"" else recordC.country
                )
                .exists(Country.CONTENT_URI)
            if (!countryExist) {
                val rec = CountryRecord()
                if (!(recordC.country == null || recordC.country == "")) {
                    rec.country = recordC.country
                }
                var country = Locale.getDefault().country
                if (country.length < 2) {
                    country = "DE"
                }
                var showCountry = if (country == recordC.country) 1 else 0
                val manager = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
                val isoSim = manager.simCountryIso
                val isoNetwork = manager.networkCountryIso
                if (country == isoSim) {
                    showCountry = 1
                }
                if (country == isoNetwork) {
                    showCountry = 1
                }

                rec.show = showCountry.toLong()
                rec.save()
                Timber.d("${rec.country} Country added ${rec.show}")
            }
        }

        //reset countries to show
        if (!MxPreferences.instance.firstTimeLocation && locationHelper.isAmericaShown) {
            //FIXME for US
            // when locations is confirmed and we are in US
            // currently to nothing. Flavor US should handle this
            Timber.d("We are not first time, let's keep America")
        } else if (!MxPreferences.instance.firstTimeCountry) {
            if (SQuery.newQuery().count(Country.CONTENT_URI) > 2) {
                Timber.d("We are not firstTimeCountry, hide Europe")
                locationHelper.hideAmerica(context)
                MxPreferences.instance.firstTimeCountry = true
            } else {
                Timber.d("We are not firstTimeCountry, Nothing to do with hide/show countries")
            }
        } else
            Timber.d("Nothing to do with hide/show countries")

        val countries = SQuery.newQuery()
            .expr(Country.COUNTRY, Op.EQ, "zz")
            .select<CountryRecord>(Country.CONTENT_URI)
        for (recordC in countries) {
            SQuery.newQuery()
                .expr(Country._ID, Op.EQ, recordC.id)
                .delete(Country.CONTENT_URI, false)
        }
        return result
    }

    private fun requestLastLocation() {
        try {
            if (!(ActivityCompat.checkSelfPermission(
                    operationContext.applicationContext,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) != PackageManager.PERMISSION_GRANTED &&
                        ActivityCompat.checkSelfPermission(
                            operationContext.applicationContext,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        ) != PackageManager.PERMISSION_GRANTED)
            ) {
                LocationServices.getFusedLocationProviderClient(operationContext.applicationContext).lastLocation
                    .addOnSuccessListener { last -> lastKnown = last }
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        var importStatusMessage: MutableLiveData<ImportStatusMessage> = MutableLiveData()
        var adminImportStatusCalMessage: MutableLiveData<ImportStatusMessage> = MutableLiveData()

        private const val IMPORT_REC = "Import"
        private const val DOWNLOAD = "Download/Import"

        const val COUNTRY_RESULT = "country_result"
        var LOCATION = "location"
        var SOURCE = "source"
        private const val BLOCK_SIZE = 49
        const val RECALC_TRACKS = "recalcTracks"
        private var imported = 0

        private fun bulkInsertMechanoid(
            context: Context,
            contentValuesList: MutableList<ContentValues>,
            uri: Uri,
            ges: Int,
            was: String,
            previousImported: Int
        ): Int {
            imported += contentValuesList.size
            LoggingHelper.setMessage(IMPORT_REC + " " + was + " " + imported + "/" + (ges + previousImported))
            val contentValues = arrayOfNulls<ContentValues>(contentValuesList.size)
            for ((i, values) in contentValuesList.withIndex()) {
                contentValues[i] = values
            }
            contentValuesList.clear()

            context.contentResolver.bulkInsert(uri, contentValues)
            return contentValuesList.size
        }

        private fun deleteFile(localThumb: String) {
            if (localThumb != "") {
                val toDel = File(localThumb)
                if (toDel.exists()) {
                    toDel.delete()
                }
            }
        }

        @Throws(RemoteException::class, OperationApplicationException::class)
        private fun doApplyBatch(
            context: OperationContext,
            ops: ArrayList<ContentProviderOperation>,
            ges: Int,
            was: String,
            @Suppress("SameParameterValue") previousImported: Int
        ): Int {
            if (context.isAborted) {
                return 0
            }

            imported += ops.size
            context.applicationContext.contentResolver.applyBatch(CONTENT_AUTHORITY, ops)
            val zlr = 0
            LoggingHelper.setMessage(IMPORT_REC + " " + was + " " + imported + "/" + (ges + previousImported))
            ops.clear()
            return zlr
        }
    }
}
