package wekb.kbart

import grails.gorm.transactions.Transactional
import wekb.RefdataCategory
import wekb.RefdataValue
import wekb.TIPPCoverageStatement
import wekb.TitleInstancePackagePlatform
import wekb.UpdatePackageInfo
import wekb.helper.RCConstants

import java.time.LocalDate
import java.time.ZoneId
import java.time.DateTimeException
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

@Transactional
class KbartCoverageSyncService {

    KbartImportService kbartImportService

    private static final String DEPTH_CATEGORY = RCConstants.TIPPCOVERAGESTATEMENT_COVERAGE_DEPTH
    private static final String ACCESS_TYPE_CATEGORY = RCConstants.TIPP_ACCESS_TYPE

    private static final Set<String> VALID_DEPTHS = ['fulltext', 'selected articles', 'abstracts'] as Set

    private static final Set<String> VALID_ACCESS_TYPES = ['p', 'f', 'free', 'paid'] as Set

    private static final DateTimeFormatter DATE_FORMAT_DE = DateTimeFormatter.ofPattern('dd.MM.uuuu').withResolverStyle(ResolverStyle.STRICT)

    private static final DateTimeFormatter DATE_FORMAT_SLASH = DateTimeFormatter.ofPattern('dd/MM/uuuu').withResolverStyle(ResolverStyle.STRICT)

    private static final List<String> IDENTITY_FIELDS = [
            'startDate',
            'startVolume',
            'startIssue',
            'endDate',
            'endVolume',
            'endIssue'
    ]

    private static final List<String> FIELDS = [
            'startDate', 'endDate',
            'startVolume', 'endVolume',
            'startIssue', 'endIssue',
            'embargo', 'coverageNote', 'coverageDepth',
            'accessType'
    ]

    private static final Map<String, String> KBART_PROPERTIES = [
            startDate    : 'date_first_issue_online',
            endDate      : 'date_last_issue_online',
            startVolume  : 'num_first_vol_online',
            endVolume    : 'num_last_vol_online',
            startIssue   : 'num_first_issue_online',
            endIssue     : 'num_last_issue_online',
            embargo      : 'embargo_info',
            coverageNote : 'notes',
            coverageDepth: 'coverage_depth',
            accessType   : 'access_type'
    ].asImmutable()


    @Transactional
    Map createOrUpdateCoverageForTipp(TitleInstancePackagePlatform tipp, List coverage, UpdatePackageInfo updatePackageInfo, boolean newTipp = false) {

        if (!tipp?.id) {
            throw new IllegalArgumentException('No TIPP')
        }
        if (coverage == null) {
            throw new IllegalArgumentException('No coverages')
        }

        if (!updatePackageInfo?.id) {
            throw new IllegalArgumentException('No UpdatePackageInfo')
        }

        List<Map> normalized = normalizeAll(coverage)
        if (normalized == null) {
            throw new IllegalStateException('Fail normalized coverage')
        }

        Map<List, Map> uniqueByKey = new LinkedHashMap<>()
        normalized.each { Map data ->

            List key = identityKeyOf(data)

            if (!uniqueByKey.containsKey(key)) {
                uniqueByKey[key] = data

            } else if (keyOf(uniqueByKey[key]) != keyOf(data)) {
                log.warn("Conflicting KBART coverage statements for TIPP ${tipp.id}, identity=${key}.Keeping first coverage statement.")
            }
        }

        TitleInstancePackagePlatform processedTipp = TitleInstancePackagePlatform.lock(tipp.id)
        if (!processedTipp) {
            throw new IllegalStateException("TIPP ${tipp.id} not found")
        }

        UpdatePackageInfo processedUpdatePackageInfo = UpdatePackageInfo.get(updatePackageInfo.id)

        if (!processedUpdatePackageInfo) {
            throw new IllegalStateException("UpdatePackageInfo ${updatePackageInfo.id} not found")
        }

        List<TIPPCoverageStatement> existing = TIPPCoverageStatement.findAllByTipp(processedTipp, [sort: 'id', order: 'asc'])

        Map<List, List<TIPPCoverageStatement>> existingByKey = existing.groupBy { TIPPCoverageStatement item -> identityKeyOf(item)}

        Set<Long> retainedIds = new HashSet<>()
        List<Map> toCreate = []
        List<Map> toUpdate = []

        int unchanged = 0
        int updated = 0
        int created = 0
        int deleted = 0

        uniqueByKey.each { List key, Map data ->
            List<TIPPCoverageStatement> matches = existingByKey[key]
            if (matches) {
                TIPPCoverageStatement match = matches.remove(0)
                retainedIds.add(match.id)

                if (keyOf(match) != keyOf(data)) {
                    toUpdate.add([statement: match, data     : data])
                } else {
                    unchanged++
                }
            } else {
                toCreate.add(data)
            }
        }

        List<TIPPCoverageStatement> toDelete = existing.findAll {!retainedIds.contains(it.id)}

        toDelete.each { TIPPCoverageStatement statement ->

            String oldValue = coverageToString(statement)
            statement.delete(flush: false)

            if (!newTipp) {
                kbartImportService.createUpdateTippInfoByTippChange(processedTipp, processedUpdatePackageInfo, 'coverage', 'coverageStatements', oldValue, null)
            }

            deleted++
        }

        if (deleted > 0) {
            TIPPCoverageStatement.withSession { session ->
                session.flush()
            }
        }

        if (deleted > 0) {

            TIPPCoverageStatement.withSession { session ->
                session.flush()
            }
        }

        toUpdate.each { Map entry ->
            TIPPCoverageStatement statement = entry.statement as TIPPCoverageStatement
            Map data = entry.data as Map

            if (keyOf(statement) != keyOf(data)) {

                FIELDS.each { String field ->

                    def oldValue = statement."${field}"
                    def newValue = data[field]

                    if (comparableValue(oldValue) != comparableValue(newValue)) {
                        kbartImportService.createUpdateTippInfoByTippChange(processedTipp, processedUpdatePackageInfo, KBART_PROPERTIES[field], "coverageStatements.${field}".toString(), formatCoverageValue(oldValue), formatCoverageValue(newValue))
                    }
                }

                copyFields(statement, data)

                statement.save(failOnError: true)

                updated++

            } else {
                unchanged++
            }
        }

        toCreate.each { Map data ->
            TIPPCoverageStatement statement = new TIPPCoverageStatement(uuid: UUID.randomUUID().toString(), tipp: processedTipp)
            copyFields(statement, data)
            statement.save(failOnError: true)
            if (!newTipp) {
                kbartImportService.createUpdateTippInfoByTippChange(processedTipp, processedUpdatePackageInfo, 'coverage', 'coverageStatements', null, coverageToString(statement))
            }
            created++
        }

        if (created || deleted || updated) {
            processedTipp.kbartImportRunning = true
            processedTipp.lastUpdated = new Date()
            processedTipp.save(failOnError: true)
        }

        TIPPCoverageStatement.withSession { session -> session.flush()}

        Map result = [tippId: processedTipp.id, incoming: uniqueByKey.size(), unchanged: unchanged, created: created, deleted: deleted, updated: updated]

        log.debug("KBART Coverage Sync successful: ${result}")

        return result
    }

    private void copyFields(TIPPCoverageStatement statement, Map data) {
        FIELDS.each { String field ->
            statement."${field}" = data[field]
        }
    }

    private String formatCoverageValue(Object value) {

        if (value == null) {
            return null
        }

        if (value instanceof Date) {

            return new Date(value.time).toInstant().atZone(ZoneId.systemDefault()).toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE)
        }

        if (value instanceof RefdataValue) {

            return value.value?.toString()
        }

        return value.toString()
    }

    private Object comparableValue(Object value) {

        if (value == null) {
            return null
        }

        if (value instanceof Date) {
            return value.time
        }

        if (value instanceof RefdataValue) {
            return value.id ?: value.value
        }

        return value
    }

    List<Map> normalizeAll(List rows) {
        if (rows == null) {
            throw new IllegalArgumentException(
                    'Coverage-Rows is null'
            )
        }

        List<Map> result = []
        Set<List> seen = new HashSet<>()

        rows.eachWithIndex { row, int index ->
            if (row == null) {
                throw new IllegalArgumentException(
                        "Coverage-Row ${index + 1} is null"
                )
            }

            Map normalized = normalize(row)
            List key = keyOf(normalized)

            if (seen.add(key)) {
                result << normalized
            }
        }

        return result
    }

    Map normalize(def row) {
        Map result = [
                startDate    : parseDate(field(row, 'startDate', 'date_first_issue_online'), false),
                endDate      : parseDate(field(row, 'endDate', 'date_last_issue_online'), true),

                startVolume  : clean(field(row, 'startVolume', 'num_first_vol_online')),
                endVolume    : clean(field(row, 'endVolume', 'num_last_vol_online')),

                startIssue   : clean(field(row, 'startIssue', 'num_first_issue_online')),
                endIssue     : clean(field(row, 'endIssue', 'num_last_issue_online')),

                embargo      : clean(field(row, 'embargo', 'embargo_info')),

                coverageNote : clean(field(row, 'coverageNote', 'notes')),

                coverageDepth: normalizeDepth(field(row, 'coverageDepth', 'coverage_depth')),
                accessType: normalizeAccessType(field(row, 'accessType', 'access_type'))
        ]

        /*if (result.startDate && result.endDate && result.startDate.after(result.endDate)) {
            throw new IllegalArgumentException('Coverage-EndDate before start date')
        }
        */

        return result
    }

    private Object field(def row, String primary, String alternative) {
        if (row instanceof Map) {
            return row.containsKey(primary)
                    ? row[primary] : row[alternative]
        }

        def meta = row.metaClass

        if (meta.hasProperty(row, primary)) {
            return row."$primary"
        }
        if (meta.hasProperty(row, alternative)) {
            return row."$alternative"
        }

        return null
    }

    private String clean(Object value) {
        if (value == null) return null

        String text = value.toString().trim()
        return text.isEmpty() ? null : text
    }

    private Date parseDate(Object value, boolean end) {
        if (value == null) return null

        if (value instanceof LocalDate) {
            return toDate((LocalDate) value)
        }

        if (value instanceof Date) {
            return new Date(((Date) value).time)
        }

        String text = clean(value)
        if (!text) return null

        try {
            LocalDate date

            // YYYY
            if (text ==~ /\d{4}/) {
                int year = Integer.parseInt(text)
                date = LocalDate.of(year, end ? 12 : 1, end ? 31 : 1)

                // YYYY-MM
            } else if (text ==~ /\d{4}-\d{2}/) {
                date = LocalDate.parse(text + '-01')
                if (end) {
                    date = date.withDayOfMonth(date.lengthOfMonth())
                }

                // YYYY-MM-DD
            } else if (text ==~ /\d{4}-\d{2}-\d{2}/) {
                date = LocalDate.parse(text)

                // DD.MM.YYYY
            } else if (text ==~ /\d{2}\.\d{2}\.\d{4}/) {

                date = LocalDate.parse(text, DATE_FORMAT_DE)

                // DD/MM/YYYY
            } else if (text ==~ /\d{2}\/\d{2}\/\d{4}/) {

                date = LocalDate.parse(text, DATE_FORMAT_SLASH)

            } else {
                throw new IllegalArgumentException("Invalid KBART-Date: ${text}")
            }

            return toDate(date)

        } catch (DateTimeException e) {
            throw new IllegalArgumentException("Invalid KBART-Date: ${text}", e)
        }
    }

    private Date toDate(LocalDate date) {
        return Date.from(date.atStartOfDay(ZoneId.systemDefault()).toInstant())
    }

    private RefdataValue normalizeDepth(Object value) {
        if (value == null) {return null}

        if (value instanceof RefdataValue) {
            return value
        }

        String text = clean(value)

        if (!text) {return null}

        List<String> depths = text.split(';').collect {
            it.trim().toLowerCase(Locale.ROOT)
        }

        if (depths.any { !VALID_DEPTHS.contains(it) }) {
            throw new IllegalArgumentException("Unknown KBART-CoverageDepth: ${text}")
        }

        String canonical = depths.unique().join(';')

        RefdataValue result = RefdataCategory.lookup(DEPTH_CATEGORY, canonical)

        if (!result && canonical == 'fulltext') {
            result = RefdataCategory.lookup(DEPTH_CATEGORY, 'Fulltext')
        }

        if (!result) {
            throw new IllegalArgumentException("CoverageDepth not in WEKB-Refdata: " + "${canonical}")
        }

        return result
    }

    private RefdataValue normalizeAccessType(Object value) {
        if (value == null) {return null}

        if (value instanceof RefdataValue) {
            return value
        }

        String text = clean(value)

        if (!text) {
            return null
        }

        String normalized = text.toLowerCase(Locale.ROOT)

        if (!VALID_ACCESS_TYPES.contains(normalized)) {

            throw new IllegalArgumentException(
                    "Unknown KBART-AccessType: ${text}"
            )
        }

        switch (normalized) {

            case 'p':
            case 'paid':
                text = 'Paid'
                break

            case 'f':
            case 'free':
                text = 'Free'
                break
        }

        RefdataValue result = RefdataCategory.lookup(ACCESS_TYPE_CATEGORY, text)

        if (!result) {
            throw new IllegalArgumentException(
                    "AccessType not in WEKB-Refdata: ${text}"
            )
        }

        return result
    }

    List keyOf(def data) {
        return FIELDS.collect { String name ->
            comparableValue(data."${name}")
        }
    }

    private List identityKeyOf(def data) {
        return IDENTITY_FIELDS.collect { String name ->
            comparableValue(data."${name}")
        }
    }

    private String coverageToString(def coverage) {

        return FIELDS.collect { String field ->

            String value = formatCoverageValue(coverage."${field}")

            return "${field}: ${value ?: '-'}"

        }.join(', ')
    }
}