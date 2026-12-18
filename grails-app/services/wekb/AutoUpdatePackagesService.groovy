package wekb

import grails.core.GrailsApplication
import grails.gorm.transactions.NotTransactional
import grails.plugins.mail.MailService
import wekb.kbart.KbartProcessService
import wekb.helper.RDStore
import grails.gorm.transactions.Transactional
import wekb.tools.FileCheck
import wekb.tools.FtpConnectToolKit
import wekb.utils.ServerUtils

import groovyx.gpars.GParsPool
import wekb.tools.HttpConnectToolkit
import wekb.tools.KbartFileToolkit

import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipException

import javax.net.ssl.SSLException

@Transactional
class AutoUpdatePackagesService {

    KbartProcessService kbartProcessService
    GrailsApplication grailsApplication
    MailService mailService
    ExportService exportService

    static final THREAD_POOL_SIZE = 4

    private final Set<Long> runningPackages = ConcurrentHashMap.newKeySet()

    @NotTransactional
    void findPackageToUpdateOnAutoUpdate() {
        long startedAt = System.currentTimeMillis()
        log.info('findPackageToUpdateOnAutoUpdate: start')

        List<Long> ids = Package.withNewTransaction {
            Package.executeQuery('''select p.id from Package p where p.kbartSource is not null
                and p.kbartSource.automaticUpdates = true
                and (p.kbartSource.lastRun is null or p.kbartSource.lastRun < current_date)
                order by p.kbartSource.lastRun''') as List<Long>
        }
       
        GParsPool.withPool(THREAD_POOL_SIZE) {
            ids.eachParallel { Long pkgID ->
                Thread.currentThread().name = "AutoUpdate-${pkgID}"
                try {
                    Map packageRun = Package.withNewTransaction {
                        Package p = Package.get(pkgID)
                        if (!p.kbartSource)
                            return [run: false, message: 'No Source set. Update is not starting.', statusId: RDStore.UPDATE_STATUS_FAILED.id]
                        if (p.kbartSource.status in [RDStore.KBC_STATUS_REMOVED, RDStore.KBC_STATUS_DELETED]) {
                            return [run: false, message: 'Source status is deleted or removed. Update is not starting.', statusId: RDStore.UPDATE_STATUS_FAILED.id]
                        }
                        if (p.status in [RDStore.KBC_STATUS_REMOVED, RDStore.KBC_STATUS_DELETED]) {
                            return [run: false, message: 'Package status is deleted or removed. Update is not starting.', statusId: RDStore.UPDATE_STATUS_INFO.id]
                        }
                        if (!p.kbartSource.frequency) {
                            return [run: false, message: 'Source frequency is not set. Update is not starting.', statusId: RDStore.UPDATE_STATUS_FAILED.id]
                        }
                        [run: p.kbartSource.needsUpdate()]
                    }
                    if (packageRun.run) {
                        startAutoPackageUpdate(pkgID)
                    } else if (packageRun.message) {
                        createAutoUpdateInfo(pkgID, packageRun.statusId, packageRun.message, true)
                    }
                } catch (Exception e) {
                    log.error("Automatic KBART update failed for package ${pkgID}", e)
                    try {
                        if (!grailsApplication.config.getProperty('grails.mail.disabled', Boolean)) {
                            String prefix = ServerUtils.getCurrentServer() == ServerUtils.SERVER_PROD ? '' : "${ServerUtils.getCurrentServerSystemId()} - "
                            mailService.sendMail {
                                to 'wekb@hbz-nrw.de', 'moetez.djebeniani@hbz-nrw.de'
                                from 'wekb Server <wekb-autoUpdatePackagesJob@wekbServer>'
                                subject "${prefix}we:kb Auto Update Packages Job"
                                text "Error updating package ${pkgID}: ${e.message}"
                            }
                        }
                    } catch (Exception mailError) {
                        log.error("Unable to send automatic update failure email for package ${pkgID}", mailError)
                    }
                    e.printStackTrace()
                }
            }
        }
        log.info("findPackageToUpdateOnAutoUpdate: finished after ${System.currentTimeMillis() - startedAt} ms")
    }

    /**
     * Background entry point: use IDs across thread/transaction boundaries.
     */
    @NotTransactional
    void startAutoPackageUpdate(Package pkg) {
        if (!pkg?.id) throw new IllegalArgumentException('Package must be persisted')
        startAutoPackageUpdate(pkg.id as Long)
    }

    @NotTransactional
    void startAutoPackageUpdate(Long pkgID) {
        if (!pkgID) {
            return
        }

        if (!runningPackages.add(pkgID)) {

            log.warn("Package update already running: ${pkgID}")

            return
        }

        Map<String, Long> statusIds = [:]

        Date startTime = new Date()
        Long infoID = null
        String lastUpdateURL = ''
        File file = null
        String currentFileHash = null

        try {

            log.info("Begin startAutoPackageUpdate Package ID=${pkgID}")

            statusIds = RefdataValue.withNewTransaction {

                return [
                        successful: RDStore.UPDATE_STATUS_SUCCESSFUL.id,
                        failed    : RDStore.UPDATE_STATUS_FAILED.id,
                        warning   : RDStore.UPDATE_STATUS_WARNING.id,
                        info      : RDStore.UPDATE_STATUS_INFO.id
                ]
            }


            Map state = Package.withNewTransaction {
                Package p = Package.get(pkgID)
                KbartSource source = p.kbartSource
                if (source.status in [RDStore.KBC_STATUS_REMOVED, RDStore.KBC_STATUS_DELETED]) {
                    return [error: "Source status is ${source.status?.value}. Update is not starting.", statusId: RDStore.UPDATE_STATUS_INFO.id]
                }
                if (!p.nominalPlatform) return [error: 'No platform is set for this package.', statusId: RDStore.UPDATE_STATUS_FAILED.id]
                [fromFTP: source.defaultSupplyMethod?.id == RDStore.KS_DSMETHOD_FTP.id,
                 fromURL: source.defaultSupplyMethod?.id == RDStore.KS_DSMETHOD_HTTP_URL.id,
                 ftpServerUrl: source.ftpServerUrl,
                 url: source.url,
                 urlToken     : source.urlToken,
                 lastUpdateUrl: source.lastUpdateUrl,
                 lastRun: source.lastRun,
                 sourceID: source.id,
                 sourceDate: p.dateCreated,
                 tippCount: p.getTippCount()]
            }

            if (state.error) {
                createAutoUpdateInfo(pkgID, state.statusId, state.error, true)
                return
            }
            infoID = createAutoUpdateInfo(pkgID, statusIds.successful, 'Starting package update.', false, startTime)
            lastUpdateURL = state.lastUpdateUrl ?: state.url ?: ''


            boolean fromFTP = state.fromFTP
            boolean fromURL = state.fromURL

            try {

                KbartFileToolkit.checkInterrupted()

                if (fromFTP) {

                    lastUpdateURL = null

                    updateAutoInfo(infoID, [updateFromFTP: true, updateFromURL: false, lastUpdateUrl: null, updateUrl: null])

                    if (!state.ftpServerUrl?.trim()) {
                        throw new IOException('No FTP server URL defined in the package source.')
                    }

                    KbartSource source = KbartSource.withNewTransaction {
                        KbartSource.get(state.sourceID)
                    }

                    if (!source) {
                        throw new IOException('KBART source no longer exists.')
                    }

                    file = downloadAndPrepareKbartFile {FtpConnectToolKit.ftpConnectAndGetFile(source.ftpServerUrl, source.ftpDirectory, source.ftpFileName, source.ftpUsername, source.ftpPassword)}

                } else if (fromURL) {

                    updateAutoInfo(infoID, [updateFromURL: true, updateFromFTP: false, lastUpdateUrl: lastUpdateURL])

                    String sourceUrl = HttpConnectToolkit.normalizeUrl(state.url)

                    if (!sourceUrl) {
                        throw new IOException('No URL defined in the package source.')
                    }

                    List<URL> candidates = HttpConnectToolkit.buildKbartUrlCandidates(sourceUrl, state.lastUpdateUrl, state.tippCount == 0 ? null : state.lastRun, state.sourceDate)

                    if (state.urlToken?.trim() && candidates) {

                        URL sourceOrigin = HttpConnectToolkit.getURLWithProtocol(sourceUrl.replaceAll(/\{YYYY(?:[-_.\/]?MM)(?:[-_.\/]?DD)\}/, '20261210'))

                        if (!sourceOrigin) {
                            throw new IOException('Invalid KBART source URL.')
                        }

                        candidates = candidates.findAll { URL candidate ->

                            HttpConnectToolkit.isSameOrigin(sourceOrigin, candidate)
                        }
                    }

                    if (!candidates) {

                        throw new IOException('No valid KBART URL candidates found.')
                    }

                    List<String> downloadErrors = []
                    String lastDownloadError

                    for (URL candidate : candidates) {

                        KbartFileToolkit.checkInterrupted()

                        lastUpdateURL = candidate.toExternalForm()

                        try {

                            file = downloadAndPrepareKbartFile {

                                exportService.kbartFromUrl(candidate.toExternalForm(), state.urlToken)
                            }

                            break

                        } catch (Exception e) {

                            if (isKbartProcessingInterrupted(e)) {
                                throw e
                            }

                            String message = "${getKbartProcessingErrorMessage(e)}"
                            downloadErrors.add(message)
                            lastDownloadError = message
                            log.debug(message)
                        }
                    }

                    updateAutoInfo(infoID, [lastUpdateUrl: lastUpdateURL])

                    if (!file) {

                        String errorMessage = 'No valid KBART file found by URL. '

                        if (lastDownloadError) {
                            errorMessage += lastDownloadError
                        }

                        if (downloadErrors) {
                            //errorMessage += '\n' + downloadErrors.join('\n')
                            log.warn(errorMessage)
                        }
                        throw new IOException(errorMessage)
                    }

                } else {

                    throw new IOException('Default supply method is not configured.')
                }

                // Final technical validation before further processing.
                KbartFileToolkit.checkInterrupted()

                KbartFileToolkit.validateFile(file)

                KbartSource source = KbartSource.withNewTransaction {
                    KbartSource.get(state.sourceID)
                }

                if (!source) {

                    throw new IOException('KBART source no longer exists.')
                }

                currentFileHash = FileCheck.computeHash(file)

                if (!FileCheck.hasFileChanged(source.kbartFileHash, currentFileHash)) {
                    KbartSource.withNewTransaction {

                        KbartSource processedSource = KbartSource.get(state.sourceID)

                        if (processedSource) {
                            processedSource.lastRun = new Date()
                            processedSource.save(failOnError: true)
                        }
                    }

                    finishAutoInfo(infoID, statusIds.info, 'No changes in file; same file as last update.', lastUpdateURL)
                    KbartFileToolkit.deleteTemporaryFile(file)
                    file = null

                    return
                }

            } catch (Exception e) {

                KbartFileToolkit.deleteTemporaryFile(file)
                file = null
                boolean interrupted = isKbartProcessingInterrupted(e)
                String errorMessage

                if (interrupted) {
                    errorMessage = 'KBART processing interrupted.'

                } else if (e instanceof FtpConnectToolKit.FtpDownloadException) {

                    errorMessage = 'FTP KBART download failed.\n' + FtpConnectToolKit.getFtpErrorMessage(e)

                } else {

                    errorMessage = getKbartProcessingErrorMessage(e)
                }

                log.error("KBART package update failed. Package ID: ${pkgID}. Error: ${e}")

                try {

                    finishAutoInfo(infoID, statusIds.failed, errorMessage, lastUpdateURL)

                } finally {

                    if (interrupted) {

                        Thread.currentThread().interrupt()
                    }
                }

                return
            }


            KbartFileToolkit.checkInterrupted()

            List rows = kbartProcessService.kbartProcess(file, lastUpdateURL, infoID)

            if (!rows) {

                boolean preserveStatus = UpdatePackageInfo.withNewSession {

                            UpdatePackageInfo.withNewTransaction {

                                UpdatePackageInfo current = UpdatePackageInfo.get(infoID)

                                if (!current) {
                                    throw new IllegalStateException("UpdatePackageInfo not found: ${infoID}")
                                }

                                return current.status?.id in [RDStore.UPDATE_STATUS_FAILED.id, RDStore.UPDATE_STATUS_WARNING.id]
                            }
                        }

                if (!preserveStatus) {
                    finishAutoInfo(infoID, statusIds.failed, 'The KBART file contains no rows.', lastUpdateURL)
                }

                return
            }

            KbartFileToolkit.checkInterrupted()

            UpdatePackageInfo result = kbartProcessService.kbartImportProcess(rows, pkgID, lastUpdateURL, infoID, currentFileHash)

            if (!result) {

                throw new IllegalStateException('KBART import returned no UpdatePackageInfo.')
            }

            Long resultStatusId = UpdatePackageInfo.withNewSession {
                UpdatePackageInfo.withNewTransaction {
                    UpdatePackageInfo.get(infoID)?.status?.id
                }
            }

            if (resultStatusId != statusIds.successful) {
                log.warn("KBART import was not fully successful for package ${pkgID}; source hash will not be updated.")
                return
            }
        } catch (Exception e) {
            log.error("Error by startAutoPackageUpdate for package ${pkgID}", e)

            e.printStackTrace()

            if (infoID) {
                try {
                    finishAutoInfo(infoID, statusIds.failed,"KBART update failed: ${e.message}", lastUpdateURL)
                } catch (Exception loggingError) {
                    log.error("Cannot save failure status for UpdatePackageInfo ${infoID}", loggingError)
                }
            }
            throw e
        } finally {
            try {

                Package.withNewTransaction {
                    Package processedPkg = Package.get(pkgID)
                    if (processedPkg) {
                        kbartProcessService.cleanUpUpdateInfosTables(processedPkg)
                    }
                }

            } catch (Exception cleanupError) {

                log.error("Cannot clean up update logs for package ${pkgID}", cleanupError)

            } finally {
                KbartFileToolkit.deleteTemporaryFile(file)
                runningPackages.remove(pkgID)
                log.info("End startAutoPackageUpdate Package ID=${pkgID}")
            }
        }
    }

    private Long createAutoUpdateInfo(Long pkgID, Long statusId, String description, boolean completed, Date startTime = new Date()) {
        return UpdatePackageInfo.withNewSession {
            UpdatePackageInfo.withNewTransaction {
                Package p = Package.get(pkgID)
                if (!p) throw new IllegalStateException("Package not found: ${pkgID}")

                RefdataValue status = RefdataValue.get(statusId)

                if (!status) {
                    throw new IllegalStateException("RefdataValue not found: ${statusId}")
                }

                KbartSource source = p.kbartSource
                UpdatePackageInfo info = new UpdatePackageInfo(
                        pkg: p,
                        startTime: startTime,
                        endTime: completed ? new Date() : null,
                        status: status,
                        description: description,
                        onlyRowsWithLastChanged: false,
                        automaticUpdate: true,
                        kbartHasWekbFields: false,
                        lastRun: source?.lastRun,
                        frequency: source?.frequency)
                fillAutoUpdateCounts(info, p)
                info.save(flush: true, failOnError: true)
                info.id as Long
            }
        }
    }

    private void fillAutoUpdateCounts(UpdatePackageInfo info, Package pkg) {
        info.countPreviouslyTippsInWekb = pkg.getTippCountWithoutRemoved()
        info.countNowTippsInWekb = pkg.getTippCountWithoutRemoved()
        info.countCurrentTipps = pkg.getCurrentTippCount()
        info.countDeletedTipps = pkg.getDeletedTippCount()
    }

    private void updateAutoInfo(Long infoID, Map changes) {
        UpdatePackageInfo.withNewSession {
            UpdatePackageInfo.withNewTransaction {
                UpdatePackageInfo info = UpdatePackageInfo.get(infoID)
                if (!info) {
                    throw new IllegalStateException("UpdatePackageInfo not found: ${infoID}")
                }

                log.debug("updateAutoInfo BEFORE: ID=${info.id}, " + "version=${info.version}")

                changes.each { String key, Object value -> info[key] = value}

                if (info.isDirty()) {
                    info.save(failOnError: true, flush: true)
                    log.debug("updateAutoInfo AFTER: ID=${info.id}, " + "version=${info.version}")
                }
            }
        }
    }

    private void finishAutoInfo(Long infoID, Long statusId, String description, String url) {
        UpdatePackageInfo.withNewTransaction {
            UpdatePackageInfo info = UpdatePackageInfo.get(infoID)
            if (!info) throw new IllegalStateException("UpdatePackageInfo not found: ${infoID}")

            RefdataValue status = RefdataValue.get(statusId)
            if (!status) {
                throw new IllegalStateException("RefdataValue not found: ${statusId}")
            }

            Package pkg = Package.get(info.pkg.id)
            info.status = status
            info.description = description
            info.endTime = new Date()
            info.updateUrl = url
            fillAutoUpdateCounts(info, pkg)
            info.save(failOnError: true)
        }
    }


    @NotTransactional
    void lookupForSuccessfullUpdate(Long pkgID) {

        if (!pkgID) {
            return
        }

        Map state = Package.withNewTransaction {

            Package processedPkg = Package.get(pkgID)

            KbartSource source = processedPkg?.kbartSource

            if (!source?.url) {
                return null
            }

            return [sourceID     : source.id,
                    url          : source.url,
                    urlToken     : source.urlToken,
                    lastUpdateUrl: source.lastUpdateUrl,
                    lastRun      : source.lastRun,
                    sourceDate   : processedPkg.dateCreated
            ]
        }

        if (!state) {
            return
        }

        List<URL> updateUrls =
                HttpConnectToolkit.buildKbartUrlCandidates(state.url, state.lastUpdateUrl, state.lastRun, state.sourceDate)

        if (state.urlToken?.trim() && updateUrls) {

            URL sourceOrigin = HttpConnectToolkit.getURLWithProtocol(state.url.replaceAll(/\{YYYY(?:[-_.\/]?MM)(?:[-_.\/]?DD)\}/, '20261210'))

            if (!sourceOrigin) {
                throw new IOException('Invalid KBART source URL.')
            }

            updateUrls = updateUrls.findAll { URL candidate ->
                HttpConnectToolkit.isSameOrigin(sourceOrigin, candidate)
            }
        }

        String successfulUrl = findSuccessfulUpdateUrl(updateUrls, state.urlToken)

        if (!successfulUrl) {

            log.warn("No working update URL found for package ${pkgID}")

            return
        }

        KbartSource.withNewTransaction {

            Package processedPkg = Package.get(pkgID)

            if (processedPkg?.kbartSource?.id != state.sourceID) {

                throw new IllegalStateException("KBART source changed for package ${pkgID}")
            }

            processedPkg.kbartSource.lastUpdateUrl = successfulUrl
            processedPkg.kbartSource.kbartFileHash = null

            processedPkg.kbartSource.save(failOnError: true)
        }

        startAutoPackageUpdate(pkgID)
    }


    private String findSuccessfulUpdateUrl(List<URL> urls, String urlToken = null) {

        if (!urls) {
            return null
        }

        for (URL url : urls) {

            File file = null

            try {

                KbartFileToolkit.checkInterrupted()

                file = downloadAndPrepareKbartFile {
                    exportService.kbartFromUrl(url.toExternalForm(), urlToken)
                }

                if (file) {

                    log.info(
                            "Found valid KBART file on host ${url.host}"
                    )

                    return url.toExternalForm()
                }

            } catch (Exception e) {

                if (isKbartProcessingInterrupted(e)) {
                    throw e
                }

                log.debug("Unable to load KBART file from ${url.host}: " + getKbartProcessingErrorMessage(e))

            } finally {

                KbartFileToolkit.deleteTemporaryFile(file)
            }
        }

        return null
    }

    private File downloadAndPrepareKbartFile(
            Closure<File> downloadAction) throws Exception {

        File downloadedFile = null

        File processedFile = null

        boolean successful = false

        try {

            KbartFileToolkit.checkInterrupted()

            downloadedFile = downloadAction.call()

            KbartFileToolkit.checkInterrupted()

            processedFile = KbartFileToolkit.prepareKbartFile(downloadedFile)

            KbartFileToolkit.checkInterrupted()

            successful = true

            return processedFile

        } finally {

            // Delete the original download if processing failed
            // or if a ZIP archive was extracted.
            if (!successful || downloadedFile != processedFile) {

                KbartFileToolkit.deleteTemporaryFile(downloadedFile)
            }

            // Delete a separately processed file on failure.
            if (!successful && processedFile != downloadedFile) {

                KbartFileToolkit.deleteTemporaryFile(processedFile)
            }
        }
    }


    private static String getKbartProcessingErrorMessage(Throwable e) {

        if (!e) {
            return 'Unknown KBART processing error.'
        }

        if (isKbartProcessingInterrupted(e)) {

            return 'KBART processing interrupted.'
        }

        if (e instanceof FtpConnectToolKit.FtpDownloadException) {

            return FtpConnectToolKit.getFtpErrorMessage(e)
        }

        if (e instanceof HttpConnectToolkit.BlockedUrlException) {

            return 'HTTP connection blocked by security policy. ' +
                    (e.message ?: 'Remote connection prohibited.')
        }

        if (e instanceof HttpConnectToolkit.HttpStatusException) {

            switch (e.statusCode) {

                case 401:
                    return 'HTTP authentication required. (401)'

                case 403:
                    return 'HTTP access forbidden. (403)'

                case 404:
                    return 'KBART file not found. (404)'

                case 408:
                    return 'HTTP request timed out. (408)'

                case 410:
                    return 'KBART file is no longer available. (410)'

                case 429:
                    return 'HTTP rate limit exceeded. (429)'

                case 500:
                    return 'HTTP internal server error. (500)'

                case 502:
                    return 'HTTP bad gateway. (502)'

                case 503:
                    return 'HTTP service unavailable. (503)'

                case 504:
                    return 'HTTP gateway timeout. (504)'

                default:
                    return "HTTP request failed. (${e.statusCode})"
            }
        }

        if (e instanceof UnknownHostException) {

            return 'Unable to resolve remote hostname.'
        }

        if (e instanceof SocketTimeoutException) {

            return 'Connection or data transfer timed out.'
        }

        if (e instanceof ConnectException) {

            return 'Unable to establish remote connection.'
        }

        if (e instanceof NoRouteToHostException) {

            return 'Remote host is unreachable.'
        }

        if (e instanceof SSLException) {

            return 'SSL/TLS connection failed.'
        }

        if (e instanceof ProtocolException) {

            return 'HTTP protocol or redirect processing failed.'
        }

        if (e instanceof ZipException) {

            return 'Invalid or corrupted ZIP archive.'
        }

        if (e instanceof EOFException) {

            return e.message ?:
                    'Incomplete KBART file transfer.'
        }

        if (e instanceof SocketException) {

            return 'Remote network connection failed.'
        }

        if (e instanceof IOException ||
                e instanceof IllegalArgumentException) {

            return e.message ?:
                    'KBART file processing failed.'
        }

        return "Unexpected KBART processing error: " +
                "${e.class.simpleName}."
    }


    private static boolean isKbartProcessingInterrupted(Throwable e) {

        if (Thread.currentThread().isInterrupted()) {
            return true
        }

        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>())

        Throwable current = e

        while (current && visited.add(current)) {

            if (current instanceof InterruptedException) {

                return true
            }

            current = current.cause
        }

        return false
    }
}
