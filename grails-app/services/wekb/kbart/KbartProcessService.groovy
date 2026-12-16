package wekb.kbart

import grails.gorm.transactions.NotTransactional
import org.hibernate.SessionFactory
import wekb.Identifier
import wekb.IdentifierNamespace
import wekb.KbartSource
import wekb.Package
import wekb.Platform
import wekb.RefdataValue
import wekb.TitleInstancePackagePlatform
import wekb.UpdatePackageInfo
import wekb.UpdateTippInfo
import wekb.helper.IdentiferNamespaceStore
import wekb.helper.RDStore
import grails.gorm.transactions.Transactional
import grails.util.Holders
import wekb.tools.KbartFileToolkit
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.ZoneId
import org.apache.commons.csv.CSVFormat
import org.apache.commons.csv.CSVParser
import org.apache.commons.csv.CSVRecord

@Transactional
class KbartProcessService {

    SessionFactory sessionFactory

    KbartCoverageSyncService kbartCoverageSyncService
    KbartImportValidationService kbartImportValidationService
    KbartImportService kbartImportService

    static final String PROGRESS_VALIDATING = 'Validating Titles'
    static final String PROGRESS_UPDATING = 'Updating Titles'
    static final String PROGRESS_CREATING = 'Creating Titles'
    static final String PROGRESS_DUPLICATES = 'Removing Duplicates'
    static final String PROGRESS_DELETING = 'Deleting missing Titles'
    static final String PROGRESS_COMPLETED = 'Completed'
    static final String PROGRESS_FAILED = 'Failed'

    final Map<String, Long> errorTypeIds = RefdataValue.withNewTransaction {
                return [invalidTitle: RDStore.UPDATE_TYPE_INVAILD_TITLE.id,
                        failedTitle : RDStore.UPDATE_TYPE_FAILED_TITLE.id]
    }


    Set<String> supportedHeadersKbartV2 = [
            "publication_title",
            "print_identifier",
            "online_identifier",
            "date_first_issue_online",
            "num_first_vol_online",
            "num_first_issue_online",
            "date_last_issue_online",
            "num_last_vol_online",
            "num_last_issue_online",
            "title_url",
            "first_author",
            "title_id",
            "embargo_info",
            "coverage_depth",
            "notes",
            "publisher_name",
            "publication_type",
            "date_monograph_published_print",
            "date_monograph_published_online",
            "monograph_volume",
            "monograph_edition",
            "first_editor",
            "parent_publication_title_id",
            "preceding_publication_title_id",
            "superseding_publication_title_id",
            "access_type",

            // WEKB
            "medium",
            "doi_identifier",
            "subject_area",
            "language",
            "listprice_eur",
            "listprice_usd",
            "listprice_gbp",
            "monograph_parent_collection_title",
            "package_ezb_anchor",
            "package_isil",
            "package_isci",
            "ill_indicator",
            "title_wekb_uuid",
            "package_wekb_uuid"
    ] as Set<String>

    static final Set<String> WEKB_HEADERS = [
            'medium',
            'doi_identifier',
            'subject_area',
            'language',
            'listprice_eur',
            'listprice_usd',
            'listprice_gbp',
            'monograph_parent_collection_title',
            'package_ezb_anchor',
            'package_isil',
            'package_isci',
            'ill_indicator',
            'title_wekb_uuid',
            'package_wekb_uuid'
    ].toSet().asImmutable()

    @NotTransactional
    void kbartImportManual(Package pkg, File tsvFile){
        log.info("Beginn kbartImportManual ${pkg.name}")
        List kbartRows = []
        String lastUpdateURL = ""
        Long pkgID = pkg.id

        Long updatePackageInfoID = UpdatePackageInfo.withNewTransaction {

            Package processedPkg = Package.get(pkgID)

            if (!processedPkg) {
                throw new IllegalStateException("Package not found: ${pkgID}")
            }

            UpdatePackageInfo info = new UpdatePackageInfo(
                    pkg: processedPkg,
                    startTime: new Date(),
                    status: RDStore.UPDATE_STATUS_SUCCESSFUL,
                    description: "Starting package update.",
                    onlyRowsWithLastChanged: false,
                    automaticUpdate: false,
                    kbartHasWekbFields: false,
                    updateFromFileUpload: true
            )

            info.countPreviouslyTippsInWekb = processedPkg.getTippCountWithoutRemoved()
            info.countNowTippsInWekb = processedPkg.getTippCountWithoutRemoved()
            info.countCurrentTipps = processedPkg.getCurrentTippCount()
            info.countDeletedTipps = processedPkg.getDeletedTippCount()
            info.save(failOnError: true, flush: true)

            info.id as Long
        }

        UpdatePackageInfo updatePackageInfo

        try {
            kbartRows = kbartProcess(tsvFile, lastUpdateURL, updatePackageInfoID)

            Long currentStatusId = UpdatePackageInfo.withNewSession {

                UpdatePackageInfo.withNewTransaction {

                    UpdatePackageInfo info = UpdatePackageInfo.get(updatePackageInfoID)

                    if (!info) {
                        throw new IllegalStateException("UpdatePackageInfo not found: ${updatePackageInfoID}")
                    }

                    return info.status?.id
                }
            }

            if (currentStatusId == RDStore.UPDATE_STATUS_FAILED.id) {

                return
            }

            if (kbartRows.size() > 0) {
                String fPathSource = '/tmp/wekb/kbartImportTmp'
                String fPathTarget = Holders.grailsApplication.config.getProperty('wekb.kbartImportStorageLocation', String) ?: '/tmp/wekb/kbartImport'

                File folder = new File("${fPathTarget}")
                if (!folder.exists()) {
                    folder.mkdirs()
                }

                String packageName = "${pkg.id}"

                Path source = new File("${fPathSource}/${packageName}").toPath()
                Path target = new File("${fPathTarget}/${packageName}").toPath()
                Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)

                updatePackageInfo = kbartImportProcess(kbartRows, pkg.id, lastUpdateURL, updatePackageInfoID)
            }

            UpdatePackageInfo.withNewSession {

                UpdatePackageInfo.withNewTransaction {

                    UpdatePackageInfo info = UpdatePackageInfo.get(updatePackageInfoID)

                    if (!info) {
                        throw new IllegalStateException("UpdatePackageInfo not found: ${updatePackageInfoID}")
                    }

                    if (info.status?.id != RDStore.UPDATE_STATUS_FAILED.id) {

                        Package processedPkg = Package.get(pkgID)

                        if (processedPkg) {
                            cleanUpUpdateInfosTables(processedPkg)
                        }
                    }
                }
            }

        } catch (Exception exception) {
            log.error("Error by kbartImportManual: ${exception.message}")

            exception.printStackTrace()

            UpdatePackageInfo.withNewTransaction {

                UpdatePackageInfo info = UpdatePackageInfo.get(updatePackageInfoID)

                if (!info) {
                    throw new IllegalStateException("UpdatePackageInfo not found: ${updatePackageInfoID}", exception)
                }

                info.status = RDStore.UPDATE_STATUS_FAILED
                info.endTime = new Date()
                info.description = "An error occurred while processing the KBART file. More information can be seen in the system log."
                info.save(failOnError: true, flush: true)
            }
        }
        log.info("End kbartImportManual ${pkg.name}")
    }

    @NotTransactional
    UpdatePackageInfo kbartImportProcess(List kbartRows, Long pkgID, String lastUpdateURL, Long updateInfoID, String currentFileHash = null) {

        KbartFileToolkit.checkInterrupted()

        boolean importAlreadyFailed =
                UpdatePackageInfo.withNewTransaction {

                    UpdatePackageInfo info = UpdatePackageInfo.get(updateInfoID)

                    if (!info) {
                        throw new IllegalStateException("UpdatePackageInfo not found: ${updateInfoID}")
                    }

                    return info.status?.id == RDStore.UPDATE_STATUS_FAILED.id
                }

        if (importAlreadyFailed) {
            return UpdatePackageInfo.withNewSession {
                UpdatePackageInfo.get(updateInfoID)
            }
        }

        KbartFileToolkit.checkInterrupted()

        final Long platformID = Package.withNewTransaction {

            Package pkg = Package.get(pkgID)

            if (!pkg) {
                throw new IllegalStateException("Package not found: ${pkgID}")
            }

            Long id = pkg.nominalPlatform?.id

            if (!id) {
                throw new IllegalArgumentException('Package has no platform')
            }

            return id
        }

        final List<Map> rows = kbartRows ?: []
        boolean failedTitleProcess = false
        int processedRows = 0
        int created = 0
        int changed = 0
        int removed = 0
        int deleted = 0
        int invalid = 0


        int previouslyTipps = countTippsForImport(pkgID)

        Set<Long> seenTippIDs = new HashSet<>()
        Set<Long> tippDuplicates = new LinkedHashSet<>()

        Map<String, List<Map>> newGroups = new LinkedHashMap<>()

        List<Map> importErrors = []
        int failedErrorRecords = 0

        if (!rows) {
            markImportAs("Kbart has only Header.", updateInfoID, true)

            return UpdatePackageInfo.withNewTransaction {
                UpdatePackageInfo.get(updateInfoID)
            }
        }


        Map<String, List<Map>> groups = new LinkedHashMap<>()
        rows.eachWithIndex { Map row, int index ->

            KbartFileToolkit.checkInterrupted()

            String titleID = row.title_id?.toString()?.trim()
            String key = titleID ? "title:${titleID}" : "missing:${index}"
            if (!groups.containsKey(key)) groups[key] = []
            groups[key] << row
        }

        int validatedGroups = 0
        int totalGroups = groups.size()

        updateImportProgress(updateInfoID, 0, PROGRESS_VALIDATING)

        groups.each { String key, List<Map> titleRows ->

            KbartFileToolkit.checkInterrupted()

            String titleID = titleRows.first().title_id?.toString()?.trim()

            List<Integer> rowNumbers = titleRows.collect { Map row ->
                row.rowIndex != null ?
                        row.rowIndex as Integer + 1 :
                        rows.indexOf(row) + 1
            }

            if (!titleID) {

                failedTitleProcess = true
                invalid += titleRows.size()

                importErrors << [
                        titleID: null,
                        tippID: null,
                        rows: rowNumbers,
                        message: 'Validation failed: Missing title_id',
                        typeId: errorTypeIds.invalidTitle
                ]
                return
            }

            titleRows.each { Map row ->
                try {
                    def validation = kbartImportValidationService.tippValidateForKbart(row)
                    if (!validation.valid) {
                        failedTitleProcess = true
                        invalid++
                        importErrors << [titleID: titleID, tippID: null,
                                         rows: [row.rowIndex != null ? (row.rowIndex as Integer) + 1 : rows.indexOf(row) + 1],
                                         message: "Validation failed: ${validation.errorMessage}",
                                         typeId: errorTypeIds.invalidTitle]
                    }
                } catch (Exception e) {
                    failedTitleProcess = true
                    invalid++
                    importErrors << [titleID: titleID, tippID: null,
                                     rows: [row.rowIndex != null ? (row.rowIndex as Integer) + 1 : rows.indexOf(row) + 1],
                                     message: "Validation exception: See log.",
                                     typeId: errorTypeIds.failedTitle]
                    log.error("KBART validation failed for title_id=${titleID} in row ${row.rowIndex}", e)
                }
            }

            validatedGroups++

            if (validatedGroups % 100 == 0 || validatedGroups == totalGroups) {

                int percent = totalGroups > 0 ? Math.round(validatedGroups * 10.0 / totalGroups) as int : 10

                updateImportProgress(updateInfoID, percent, PROGRESS_VALIDATING, validatedGroups, totalGroups)
            }
        }

        if (!failedTitleProcess) {

            int processedGroups = 0
            int totalUpdateGroups = groups.size()

            groups.each { String key, List<Map> titleRows ->

                KbartFileToolkit.checkInterrupted()

                String titleID = titleRows.first().title_id.toString().trim()
                try {
                    Map outcome = TitleInstancePackagePlatform.withNewSession {

                        Map transactionOutcome = TitleInstancePackagePlatform.withNewTransaction {

                            Package processedPkg = Package.get(pkgID)
                            Platform processedPlatform = Platform.get(platformID)
                            UpdatePackageInfo processedUpdateInfo = UpdatePackageInfo.get(updateInfoID)

                            List<TitleInstancePackagePlatform> matches = kbartImportService.tippsMatchingByTitleIDAutoUpdateV2(titleID, processedPkg)

                            if (!matches) {
                                return [
                                        isNew: true,
                                ]
                            }

                            TitleInstancePackagePlatform tipp = matches.first()
                            List<Long> duplicateIDs = matches.drop(1).collect { it.id as Long }

                            Map updateResult = kbartImportService.tippImportForUpdate(tipp, titleRows.first(), processedUpdateInfo, processedPkg, processedPlatform)

                            tipp = updateResult.tippObject
                            if (!tipp) throw new IllegalStateException("TIPP update returned no TIPP for title_id=${titleID}")

                            boolean isChanged = updateResult.changedTipp == true
                            if (tipp.status?.id != RDStore.KBC_STATUS_CURRENT.id) {
                                tipp.status = RDStore.KBC_STATUS_CURRENT
                                isChanged = true
                            }
                            tipp.save(failOnError: true)

                            if (tipp.publicationType?.id == RDStore.TIPP_PUBLIC_TYPE_SERIAL.id) {

                                Map coverageResult = kbartCoverageSyncService.createOrUpdateCoverageForTipp(tipp, buildCoverageMaps(titleRows), processedUpdateInfo.id, false)
                                if (coverageResult.created || coverageResult.deleted || coverageResult.updated) {
                                    isChanged = true
                                }
                            }

                            return [
                                    isNew     : false,
                                    id        : tipp.id,
                                    changed   : isChanged,
                                    removed   : updateResult.removedTipp == true,
                                    duplicates: duplicateIDs
                            ]
                        }
                        return transactionOutcome
                    }

                    if (outcome.isNew) {
                        newGroups[titleID] = titleRows
                    } else {
                        seenTippIDs.add(outcome.id as Long)
                        tippDuplicates.addAll(outcome.duplicates as Collection<Long>)
                        processedRows += titleRows.size()
                        if (outcome.changed) changed++
                        if (outcome.removed) removed++
                    }
                } catch (Exception e) {
                    failedTitleProcess = true
                    importErrors << [titleID: titleID, tippID: null,
                                     rows: titleRows.collect { Map r ->
                                         r.rowIndex != null ? (r.rowIndex as Integer) + 1 : rows.indexOf(r) + 1
                                     },
                                     message: "Title processing failed: ${e.message}",
                                     typeId: errorTypeIds.failedTitle]
                    log.error("KBART import: failed to process title group, title_id=${titleID}", e)
                }
                finally {
                    processedGroups++

                    if (processedGroups % 100 == 0 || processedGroups == totalUpdateGroups) {

                        int percent = 10 + Math.round(processedGroups * 55.0 / totalUpdateGroups) as int

                        updateImportProgress(updateInfoID, percent, PROGRESS_UPDATING, processedGroups, totalUpdateGroups
                        )
                    }
                }
            }
        }

        if (!failedTitleProcess && newGroups) {

            final int beginCreateProgress = 65
            final int endCreateProgress = 80

            int lastCreateProgress = beginCreateProgress

            updateImportProgress(updateInfoID, beginCreateProgress, PROGRESS_CREATING, 0, newGroups.size())

            try {
                Map<String, Long> createdByTitleID = TitleInstancePackagePlatform.withNewTransaction {
                    List<Map> oneRowPerTitle = newGroups.values().collect { List<Map> group -> group.first() }

                    Set<Long> newIDs = kbartImportService.createTippBatch(oneRowPerTitle, updateInfoID, pkgID, platformID) { int processed, int total ->
                        int progress = total > 0 ? beginCreateProgress + (int) Math.floor(processed * (endCreateProgress - beginCreateProgress) / (double) total) : endCreateProgress

                        if (progress > lastCreateProgress) {
                            updateImportProgress(updateInfoID, progress, PROGRESS_CREATING, processed, total)
                            lastCreateProgress = progress
                        }
                    }

                    if (newIDs == null || newIDs.size() != newGroups.size()) {
                        throw new IllegalStateException(
                                "TIPP batch creation returned ${newIDs?.size() ?: 0} IDs; " +
                                        "expected ${newGroups.size()}")
                    }

                    IdentifierNamespace namespace = IdentiferNamespaceStore.TITLE_ID_NAMESPACE
                    if (!namespace) throw new IllegalStateException("Identifier namespace 'title_id' was not found")

                    List idPairs = Identifier.executeQuery('''
                    select distinct ident.tipp.id, ident.value
                    from Identifier ident
                    where ident.tipp.id in (:ids) and ident.namespace = :namespace''', [ids: newIDs as List<Long>, namespace: namespace])
                    Map<String, Long> result = [:]
                    idPairs.each { pair ->
                        String idValue = pair[1]?.toString()?.trim()
                        if (!newGroups.containsKey(idValue) || result.containsKey(idValue)) {
                            throw new IllegalStateException("Unexpected or duplicate title_id in created TIPP batch: ${idValue}")
                        }
                        result[idValue] = pair[0] as Long
                    }
                    if (result.keySet() != newGroups.keySet()) {
                        throw new IllegalStateException("Created TIPP identifiers do not match the requested title_id values")
                    }

                    result.each { String titleID, Long tippID ->
                        TitleInstancePackagePlatform tipp = TitleInstancePackagePlatform.get(tippID)
                        if (!tipp || tipp.pkg?.id != pkgID) {
                            throw new IllegalStateException("Created TIPP ${tippID} not found in package for title_id=${titleID}")
                        }
                        if (tipp.publicationType?.id == RDStore.TIPP_PUBLIC_TYPE_SERIAL.id) {
                            kbartCoverageSyncService.createOrUpdateCoverageForTipp(tipp, buildCoverageMaps(newGroups[titleID]), updateInfoID, true)
                        }
                    }
                    result
                }
                seenTippIDs.addAll(createdByTitleID.values())
                processedRows += newGroups.values().sum { it.size() } as int
                created += createdByTitleID.size()
            } catch (Exception e) {
                failedTitleProcess = true

                newGroups.each { String titleID, List<Map> titleRows ->
                    importErrors << [titleID: titleID, tippID: null,
                                     rows: titleRows.collect { Map r ->
                                         r.rowIndex != null ? (r.rowIndex as Integer) + 1 : (rows.indexOf(r) + 1)
                                     },
                                     message: "Title creation failed: See log.",
                                     typeId: errorTypeIds.failedTitle]
                }
                log.error('KBART import: TIPP batch creation failed', e)
            }

            if (!failedTitleProcess) {
                updateImportProgress(updateInfoID, endCreateProgress, PROGRESS_CREATING, newGroups.size(), newGroups.size())
            }

        }

        if (!failedTitleProcess && tippDuplicates) {

            updateImportProgress(updateInfoID, 85, PROGRESS_DUPLICATES)

            try {
                TitleInstancePackagePlatform.withNewTransaction {
                    UpdatePackageInfo processedUpdateInfo = UpdatePackageInfo.get(updateInfoID)
                    tippDuplicates.findAll { Long id -> !seenTippIDs.contains(id) }.each { Long id ->

                        KbartFileToolkit.checkInterrupted()

                        TitleInstancePackagePlatform duplicate = TitleInstancePackagePlatform.get(id)
                        if (duplicate && duplicate.pkg?.id == pkgID && duplicate.status?.id != RDStore.KBC_STATUS_REMOVED.id) {
                            String previousStatus = duplicate.status.value
                            duplicate.status = RDStore.KBC_STATUS_REMOVED
                            duplicate.save(failOnError: true)
                            Date now = new Date()
                            new UpdateTippInfo(
                                    uuid: UUID.randomUUID().toString(),
                                    description: "Remove Title '${duplicate.name}' because it is a duplicate in WEKB!",
                                    tipp: duplicate,
                                    startTime: now,
                                    endTime: now,
                                    status: RDStore.UPDATE_STATUS_SUCCESSFUL,
                                    type: RDStore.UPDATE_TYPE_REMOVED_TITLE,
                                    oldValue: previousStatus,
                                    newValue: 'Removed',
                                    tippProperty: 'status',
                                    kbartProperty: 'status',
                                    updatePackageInfo: processedUpdateInfo
                            ).save(failOnError: true)
                            removed++
                        }
                    }
                }
            } catch (Exception e) {
                failedTitleProcess = true
                importErrors << [titleID: null, tippID: null, rows: [],
                                 message: "Title duplicate cleanup failed: See log.",
                                 typeId: errorTypeIds.failedTitle]
                log.error('KBART import: duplicate cleanup failed', e)
            }
            updateImportProgress(updateInfoID, 90, PROGRESS_DUPLICATES)
        }

        if (!failedTitleProcess) {

            updateImportProgress(updateInfoID, 91, PROGRESS_DELETING)

            try {
                int deletedInCleanup = TitleInstancePackagePlatform.withNewTransaction {
                    Package processedPkg = Package.get(pkgID)
                    UpdatePackageInfo processedUpdateInfo = UpdatePackageInfo.get(updateInfoID)
                    List<Long> statusIds = [RDStore.KBC_STATUS_CURRENT.id, RDStore.KBC_STATUS_EXPECTED.id, RDStore.KBC_STATUS_RETIRED.id]
                    List<Long> existing = TitleInstancePackagePlatform.executeQuery(
                            'select t.id from TitleInstancePackagePlatform t ' +
                                    'where t.pkg = :pkg and t.status.id in (:statusIds)',
                            [pkg: processedPkg, statusIds: statusIds])

                    Set<Long> protectedIDs = new HashSet<Long>(seenTippIDs)
                    protectedIDs.addAll(tippDuplicates)
                    List<Long> missing = existing.findAll { Long id -> !protectedIDs.contains(id) }
                    int deletedCount = 0


                    missing.each { Long id ->
                        TitleInstancePackagePlatform missingTipp = TitleInstancePackagePlatform.get(id)
                        if (missingTipp && missingTipp.pkg?.id == pkgID &&
                                missingTipp.status?.id in statusIds) {
                            String oldStatus = missingTipp.status?.value
                            missingTipp.status = RDStore.KBC_STATUS_DELETED
                            missingTipp.save(failOnError: true)
                            Date now = new Date()
                            new UpdateTippInfo(
                                    uuid: UUID.randomUUID().toString(),
                                    description: "Delete title '${missingTipp.name}' because it is missing in KBART-File.",
                                    tipp: missingTipp,
                                    startTime: now, endTime: now,
                                    status: RDStore.UPDATE_STATUS_SUCCESSFUL,
                                    type: RDStore.UPDATE_TYPE_DELETED_TITLE,
                                    oldValue: oldStatus,
                                    newValue: 'Deleted',
                                    tippProperty: 'status',
                                    kbartProperty: 'status',
                                    updatePackageInfo: processedUpdateInfo
                            ).save(failOnError: true)
                            deletedCount++
                        }
                    }
                    deletedCount
                }
                deleted += deletedInCleanup
            } catch (Exception e) {
                failedTitleProcess = true
                importErrors << [titleID: null, tippID: null, rows: [],
                                 message: "Final cleanup failed: See log.",
                                 typeId: errorTypeIds.failedTitle]
                log.error('KBART import: final cleanup failed', e)
            }

            updateImportProgress(updateInfoID, 95, PROGRESS_DELETING)
        }


        importErrors.each { Map issue ->
            try {
                List<Integer> affectedRows = (issue.rows ?: []) as List<Integer>
                List<List<Integer>> rowChunks = affectedRows ? affectedRows.collate(100) : [[]]
                rowChunks.each { List<Integer> chunk ->
                    UpdateTippInfo.withNewTransaction {
                        UpdatePackageInfo processedUpdateInfo = UpdatePackageInfo.get(updateInfoID)
                        TitleInstancePackagePlatform processedTipp = issue.tippID ? TitleInstancePackagePlatform.get(issue.tippID as Long) : null
                        String location = issue.titleID ? "title_id=${issue.titleID}" : ''
                        String rowText = chunk ? ", KBART row: ${chunk.join(', ')}" : ''
                        Date now = new Date()
                        new UpdateTippInfo(
                                uuid: UUID.randomUUID().toString(),
                                description: "${issue.message} (${location}${rowText})".toString(),
                                tipp: processedTipp,
                                startTime: now,
                                endTime: now,
                                status: RDStore.UPDATE_STATUS_FAILED,
                                type: RefdataValue.get((issue.typeId ?: errorTypeIds.failedTitle) as Long),
                                oldValue: '',
                                newValue: '',
                                tippProperty: '',
                                updatePackageInfo: processedUpdateInfo
                        ).save(failOnError: true)
                    }
                    failedErrorRecords++
                }
            } catch (Exception loggingError) {
                log.error("Unable to persist KBART error details for title_id=${issue.titleID}", loggingError)
            }
        }

        //updateImportProgress(updateInfoID, 100, PROGRESS_COMPLETED)

        int countExistingTippsAfterImport = countTippsForImport(pkgID)


        UpdatePackageInfo.withNewTransaction {
            UpdatePackageInfo info = UpdatePackageInfo.get(updateInfoID)
            Package processedPkg = Package.get(pkgID)
            info.endTime = new Date()
            info.updateUrl = lastUpdateURL
            info.onlyRowsWithLastChanged = false
            info.countKbartRows = rows.size()
            info.countProcessedKbartRows = processedRows
            info.countNewTipps = created
            info.countChangedTipps = changed
            info.countRemovedTipps = removed
            info.countDeletedTippsByProcess = deleted
            info.countInValidTipps = invalid
            info.countNowTippsInWekb = countExistingTippsAfterImport
            info.countPreviouslyTippsInWekb = previouslyTipps
            info.countCurrentTipps = info.pkg.getCurrentTippCount()
            info.countDeletedTipps = info.pkg.getDeletedTippCount()
            info.description = failedTitleProcess ?
                    "Package completed with warnings: ${failedErrorRecords} error records saved. See Update Title Infos for details." :
                    "Package Update: " +
                            "(KbartLines: ${rows.size()}, Processed Titles in this run: ${info.countProcessedKbartRows}, " +
                            "All Titles previously: ${info.countPreviouslyTippsInWekb}, All Titles now: ${info.countCurrentTipps}, Removed Titles: ${info.countRemovedTipps}, New All Titles: ${info.countNewTipps}, Changed All Titles: ${info.countChangedTipps}), Deleted All Titles: ${info.pkg.getDeletedTippCount()}, Invalid Titles: ${info.countInValidTipps}) "
            if (failedTitleProcess) info.status = RDStore.UPDATE_STATUS_WARNING
            info.save(failOnError: true)


            processedPkg.lastUpdated = new Date()
            processedPkg.save(failOnError: true)
            if (processedPkg.kbartSource && info.automaticUpdate) {
                KbartSource source = KbartSource.get(processedPkg.kbartSource.id)
                source.lastRun = new Date()
                source.lastUpdateUrl = lastUpdateURL ?: ''
                source.kbartHasWekbFields = info.kbartHasWekbFields

                if (currentFileHash) {
                    source.kbartFileHash = currentFileHash
                }

                source.save(failOnError: true)
            }

        }
        return UpdatePackageInfo.withNewTransaction {
            UpdatePackageInfo.get(updateInfoID)
        }
    }


    @NotTransactional
    List kbartProcess(File tsvFile, String lastUpdateURL, Long updatePackageInfoID) {
        log.info("Begin KbartProcess, transmitted: ${tsvFile?.length() ?: 0}")

        boolean updateInfoExists = UpdatePackageInfo.withNewTransaction {
            UpdatePackageInfo.exists(updatePackageInfoID)
        }

        if (!updateInfoExists) {
            throw new IllegalStateException("UpdatePackageInfo not found: ${updatePackageInfoID}")
        }

        int countRows = 0
        List<Map<String, Object>> result = []

        if (tsvFile == null || !tsvFile.exists() || !tsvFile.isFile()) {
            log.warn("KBART file does not exist or is not a file: ${tsvFile}")

            markImportAs("KBART file does not exist or is not a valid file. ", updatePackageInfoID)

            log.info("End KbartProcess with ${countRows} rows")
            return result
        }

        if (tsvFile.length() == 0) {
            log.warn("KBART file is empty: ${lastUpdateURL}")

            markImportAs("KBART file is empty. ", updatePackageInfoID)

            log.info("End KbartProcess with ${countRows} rows")
            return result
        }

        String encoding

        try {

            KbartFileToolkit.checkInterrupted()
            encoding = KbartFileToolkit.validateEncoding(tsvFile)
            log.debug("Detected KBART encoding: ${encoding}")

        } catch (Exception e) {

            if (Thread.currentThread().isInterrupted() || e instanceof InterruptedException) {
                throw e
            }

            log.error("Could not determine KBART encoding: ${e.message}", e)

            markImportAs(e.message ?: 'Unable to determine KBART file encoding.', updatePackageInfoID, false, lastUpdateURL)

            return []
        }

        Reader reader = null
        CSVParser parser = null

        try {

            String firstLine = KbartFileToolkit.readFirstNonEmptyLine(tsvFile, encoding)

            if (!firstLine) {
                log.warn("KBART file has no header: ${lastUpdateURL}")

                markImportAs("KBART file is empty or does not contain a header. ", updatePackageInfoID)

                return result
            }

            String delimiter = KbartFileToolkit.getDelimiter(firstLine)

            if (!delimiter) {
                log.warn("No delimiter recognized: ${lastUpdateURL}")

                markImportAs("Separator for the KBART file was not recognized. The following separators are recognized: tab, comma and semicolon. ", updatePackageInfoID)
                return result
            }

            char delimiterChar = KbartFileToolkit.resolveKbartDelimiter(delimiter)

            CSVFormat format = CSVFormat.DEFAULT.builder().setDelimiter(delimiterChar)
                    .setQuote(null)
                    .setHeader()
                    .setSkipHeaderRecord(true)
                    .setAllowMissingColumnNames(true)
                    .setIgnoreEmptyLines(true)
                    .setTrim(false)
                    .build()

            def decoder = Charset.forName(encoding)
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)

            reader = new BufferedReader(
                    new InputStreamReader(
                            tsvFile.newInputStream(),
                            decoder
                    )
            )

            parser = format.parse(reader)

            Map<String, Integer> columnIndexes =
                    new LinkedHashMap<>()

            parser.headerNames.eachWithIndex {
                String originalHeader,
                int columnIndex ->

                    String normalizedHeader = KbartFileToolkit.normalizeKbartHeader(originalHeader)

                    if (!normalizedHeader) {
                        return
                    }

                    if (columnIndexes.containsKey(normalizedHeader)) {

                        log.warn("Duplicate KBART header '${normalizedHeader}' at column ${columnIndex}; the first occurrence will be used.")

                        return
                    }

                    columnIndexes[normalizedHeader] = columnIndex
            }

            Set<String> missingMinimumHeaders = KbartFileToolkit.REQUIRED_KBART_HEADERS.findAll {!columnIndexes.containsKey(it)} as Set<String>

            if (!missingMinimumHeaders.isEmpty()) {
                log.warn("KBART file does not have required headers: " + "${missingMinimumHeaders}")

                markImportAs("KBART file does not have the required headers: ${missingMinimumHeaders.join(', ')}. ", updatePackageInfoID)

                return result
            }

            columnIndexes.keySet().each { String normalizedHeader ->
                if (!supportedHeadersKbartV2.contains(normalizedHeader)) {
                    log.info("Unhandled parameter type ${normalizedHeader}, ignoring ...")
                }
            }

            int expectedColumnCount = parser.headerNames.size()
            int importedRows = 0
            int skippedRows = 0

            boolean hasWekbFields = columnIndexes.keySet().any {
                WEKB_HEADERS.contains(it)
            }

            UpdatePackageInfo.withNewSession {
                UpdatePackageInfo.withNewTransaction {

                    UpdatePackageInfo info = UpdatePackageInfo.get(updatePackageInfoID)

                    if (!info) {
                        throw new IllegalStateException(
                                "UpdatePackageInfo not found: ${updatePackageInfoID}"
                        )
                    }

                    info.kbartHasWekbFields = hasWekbFields

                    info.save(failOnError: true, flush: true)
                }
            }

            parser.each { CSVRecord record ->

                KbartFileToolkit.checkInterrupted()

                countRows++

                if (record.size() != expectedColumnCount) {
                    log.warn("KBART row ${record.recordNumber} has an invalid column count: expected ${expectedColumnCount}, found ${record.size()}")
                }

                Map<String, Object> rowMap = [:]

                columnIndexes.each {
                    String normalizedHeader,
                    Integer columnIndex ->

                        if (!supportedHeadersKbartV2.contains(normalizedHeader)) {
                            return
                        }

                        if (columnIndex == null ||
                                columnIndex < 0 ||
                                columnIndex >= record.size()) {

                            log.debug("Column '${normalizedHeader}' at index ${columnIndex} is missing in KBART row ${record.recordNumber}")

                            return
                        }

                        String value = cleanKbartValue(record.get(columnIndex))

                        if (value != null) {
                            rowMap[normalizedHeader] = value
                        }
                }

                rowMap.rowIndex = record.recordNumber
                result << rowMap
                importedRows++


               /* if (rowMap.publication_title) {
                    rowMap.rowIndex = record.recordNumber

                    result << rowMap
                    importedRows++
                } else {
                    skippedRows++

                    log.warn("Ignoring KBART row ${record.recordNumber}: publication_title is empty or missing")

                    UpdateTippInfo updateTippInfo = new UpdateTippInfo(
                            description: "Ignoring KBART row ${record.recordNumber}: publication_title is empty or missing",
                            tipp: null,
                            startTime: new Date(),
                            endTime: new Date(),
                            status: RDStore.UPDATE_STATUS_FAILED,
                            typeId: errorTypeIds.invalidTitle,
                            oldValue: '',
                            newValue: '',
                            tippProperty: 'name',
                            kbartProperty: 'publication_title',
                            updatePackageInfo: updatePackageInfo
                    ).save()
                }*/
            }

            if (countRows == 0) {
                log.warn("KBART file contains no data rows: ${lastUpdateURL}")

                markImportAs("Kbart has only Header. ", updatePackageInfoID, true)

                return result
            }

            log.info("KBART processing completed: " +
                            "${countRows} rows processed, " +
                            "${importedRows} rows imported, " +
                            "${skippedRows} rows skipped")

        } catch (Exception exception) {
            result.clear()

            if (Thread.currentThread().isInterrupted() || exception instanceof InterruptedException) {

                throw exception
            }

            log.error("Error by KbartProcess: ${exception.message}", exception)

            markImportAs("An error occurred while processing the KBART file. More information can be seen in the system log.", updatePackageInfoID, false, lastUpdateURL)

            return []
        } finally {
            if (parser != null) {
                try {
                    parser.close()
                } catch (Exception closeException) {
                    log.warn("Could not close KBART CSV parser: ${closeException.message}")
                }
            } else if (reader != null) {
                try {
                    reader.close()
                } catch (Exception closeException) {
                    log.warn("Could not close KBART reader: ${closeException.message}")
                }
            }
        }

        log.info("End KbartProcess with ${countRows} rows")

        return result
    }

    public LocalDate convertToLocalDateViaInstant(Date dateToConvert) {
        return dateToConvert ? dateToConvert.toInstant().atZone(ZoneId.systemDefault()).toLocalDate() : null
    }



    def cleanUpUpdateInfosTables(Package pkg){
        log.info("cleanUpUpdateInfosTables for ${pkg.name} (${pkg.id})")

        Calendar cal = Calendar.getInstance()
        cal.add(Calendar.MONTH, -24)
        int updateInfosCount = UpdatePackageInfo.executeQuery("select count(*) from UpdatePackageInfo upi where upi.pkg = :pkg", [pkg: pkg])[0]

        if(updateInfosCount > 25) {
            updateInfosCount = UpdatePackageInfo.executeQuery("select count(*) from UpdatePackageInfo upi where upi.pkg = :pkg and upi.dateCreated < :cal", [pkg: pkg, cal: cal.getTime()])[0]
            List<UpdatePackageInfo> updatePackageInfoList = UpdatePackageInfo.executeQuery("select upi from UpdatePackageInfo upi where upi.pkg = :pkg and upi.dateCreated < :cal", [pkg: pkg, cal: cal.getTime()])

            log.info("Count of UpdatePackageInfos for 24 Months: ${updateInfosCount}")

            int updateTippInfosCount = UpdateTippInfo.executeQuery("select count(*) from UpdateTippInfo uti where uti.updatePackageInfo in :upi", [upi: updatePackageInfoList])[0]
            List<UpdateTippInfo> updateTippInfoList = UpdateTippInfo.executeQuery("select uti from UpdateTippInfo uti where uti.updatePackageInfo in :upi", [upi: updatePackageInfoList])

            log.info("Count of UpdateTippInfosCount for 24 Months: ${updateTippInfosCount}")

            updateTippInfoList.each {
                it.delete()
            }

            updatePackageInfoList.each {
                it.delete()
            }

        }else {
            log.info("No UpdatePackageInfos to clean. Leave the last ${updateInfosCount} UpdatePackageInfos")
        }

    }



    private static String cleanKbartValue(String value) {
        if (value == null) {
            return null
        }

        String cleaned = value
                .replace("\u0000", "")
                .replace("\r", "")
                .trim()

        return cleaned ?: null
    }

    private List<Map> buildCoverageMaps(List<Map> titleRows) {
        titleRows.findAll { Map row ->
            row.date_first_issue_online || row.date_last_issue_online ||
                    row.num_first_vol_online || row.num_first_issue_online ||
                    row.num_last_vol_online || row.num_last_issue_online ||
                    row.embargo_info || row.coverage_depth || row.notes || row.access_type
        }.collect { Map row ->
            [startDate: row.date_first_issue_online,
             endDate: row.date_last_issue_online,
             startVolume: row.num_first_vol_online,
             startIssue: row.num_first_issue_online,
             endVolume: row.num_last_vol_online,
             endIssue: row.num_last_issue_online,
             embargo: row.embargo_info,
             coverageDepth: row.coverage_depth,
             coverageNote: row.notes,
             accessType: row.access_type]
        }
    }

    private void updateImportProgress(Long updateInfoID, int percent, String phase, int processed = 0, int total = 0) {
        UpdatePackageInfo.withNewTransaction {

            UpdatePackageInfo info = UpdatePackageInfo.get(updateInfoID)

            if (!info) {
                throw new IllegalStateException("UpdatePackageInfo not found: ${updateInfoID}")
            }

            if (info.status?.id == RDStore.UPDATE_STATUS_FAILED.id) {
                return
            }

            int safePercent = Math.max(0, Math.min(99, percent))

            info.description = "Package update in progress: ${safePercent}% - ${phase}" + (total > 0 ? " (${processed}/${total})" : "")

            info.save(failOnError: true, flush: true)
        }
    }

    private void markImportAs(String description, Long updateInfoID, boolean warning = false, String lastUpdateURL = null) {

        if (!updateInfoID) {
            throw new IllegalStateException("Cannot mark KBART import: UpdatePackageInfo has no ID")
        }

        String statusValue = UpdatePackageInfo.withNewSession {

            UpdatePackageInfo.withNewTransaction {

                UpdatePackageInfo info = UpdatePackageInfo.get(updateInfoID)

                if (!info) {
                    throw new IllegalStateException("Cannot mark KBART import: UpdatePackageInfo ID=${updateInfoID} not found")
                }

                Package processedPkg = info.pkg

                if (!processedPkg) {
                    throw new IllegalStateException("Cannot mark KBART import: Package not found for UpdatePackageInfo ID=${updateInfoID}")
                }

                RefdataValue status = warning ? RDStore.UPDATE_STATUS_WARNING : RDStore.UPDATE_STATUS_FAILED

                String errorDescription = description ?: "Unknown KBART import error."

                if (lastUpdateURL && info.automaticUpdate) {
                    info.updateUrl = lastUpdateURL
                }

                int tippCount = processedPkg.getTippCountWithoutRemoved()

                info.description = errorDescription
                info.status = status
                info.endTime = new Date()

                info.countPreviouslyTippsInWekb = tippCount
                info.countNowTippsInWekb = tippCount

                info.countCurrentTipps = processedPkg.getCurrentTippCount()

                info.countDeletedTipps = processedPkg.getDeletedTippCount()

                info.save(failOnError: true, flush: true)

                return status.value_en
            }
        }

        log.warn("KBART import marked as ${statusValue}: UpdatePackageInfo ID=${updateInfoID}, reason=${description}")
    }

    private int countTippsForImport(Long pkgID) {

        TitleInstancePackagePlatform.withNewTransaction {

            List<Long> statusIds = [RDStore.KBC_STATUS_CURRENT.id, RDStore.KBC_STATUS_DELETED.id, RDStore.KBC_STATUS_RETIRED.id, RDStore.KBC_STATUS_EXPECTED.id]
            return TitleInstancePackagePlatform.executeQuery('''select count(tipp.id)
                from TitleInstancePackagePlatform tipp
                where tipp.status.id in (:statusIds)
                and tipp.pkg.id = :pkgID''', [pkgID: pkgID, statusIds: statusIds])[0] as int
        }
    }

}
