package wekb.tools

import groovy.util.logging.Slf4j
import org.mozilla.universalchardet.UniversalDetector

import java.nio.charset.Charset
import java.util.regex.Pattern
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

@Slf4j
class KbartFileToolkit {


    static final String DOWNLOAD_DIRECTORY = '/tmp/wekb/kbartExport'

    static final int BUFFER_SIZE = 65536

    static final long DEFAULT_MAX_FILE_SIZE = 2L * 1024 * 1024 * 1024 // 2 GiB

    static final int MAX_ZIP_ENTRIES = 10000

    static final int MAX_HEADER_LENGTH = 65536

    static final Set<String> REQUIRED_KBART_HEADERS = [
            'publication_title',
            'title_id',
            'title_url'
    ].toSet().asImmutable()

    static final Set<String> ALLOWED_ENCODINGS = [
            'UTF-8',
            'WINDOWS-1252',
            'UTF-16LE',
            'UTF-16BE'
    ].toSet().asImmutable()

    static final Set<String> SUPPORTED_FILE_EXTENSIONS = [
            '.txt',
            '.tsv',
            '.csv'
    ].toSet().asImmutable()


    static File createTemporaryFile(String suffix = '.txt', String directory = DOWNLOAD_DIRECTORY) {

        if (!(suffix ==~ /\.[a-zA-Z0-9]{1,10}/)) {

            throw new IllegalArgumentException('Invalid temporary file suffix.')
        }

        File folder = new File(directory)

        Files.createDirectories(folder.toPath())

        return Files.createTempFile(folder.toPath(), 'kbart_', suffix).toFile()
    }


    static void deleteTemporaryFile(File file) {

        if (!file) {
            return
        }

        try {

            Files.deleteIfExists(file.toPath())

        } catch (IOException e) {

            log.warn("Unable to delete temporary KBART file: ${file.name}")
        }
    }

    static String determineFileSuffix(String fileName, String contentType = null) {

        String name = fileName?.toLowerCase(Locale.ROOT) ?: ''

        String type = contentType?.toLowerCase(Locale.ROOT) ?: ''

        if (name.endsWith('.zip') || type.contains('application/zip') || type.contains('application/x-zip-compressed')) {
            return '.zip'
        }

        if (name.endsWith('.tsv')) {
            return '.tsv'
        }

        if (name.endsWith('.csv')) {
            return '.csv'
        }

        return '.txt'
    }


    static long copyStreamToFile(InputStream input, File target, long maximumSize = DEFAULT_MAX_FILE_SIZE, CRC32 checksum = null) throws IOException {

        if (!input || !target || maximumSize <= 0L) {
            throw new IllegalArgumentException('Invalid file copy parameters.')
        }

        long copiedBytes = 0L

        target.withOutputStream { OutputStream output ->

            byte[] buffer = new byte[BUFFER_SIZE]

            while (true) {

                checkInterrupted()

                int bytesRead = input.read(buffer)

                if (bytesRead == -1) {
                    break
                }

                if (bytesRead == 0) {
                    continue
                }

                if (bytesRead > maximumSize - copiedBytes) {
                    throw new IOException('KBART file exceeds maximum allowed size.')
                }

                output.write(buffer, 0, bytesRead)

                checksum?.update(buffer, 0, bytesRead)

                copiedBytes += bytesRead
            }
        }

        checkInterrupted()

        return copiedBytes
    }

    static boolean isNonEmptyFile(File file) {
        return file?.isFile() && file.length() > 0L
    }


    static void validateFile(File file, long expectedLength = -1L, long maximumSize = DEFAULT_MAX_FILE_SIZE) throws IOException {

        if (!isNonEmptyFile(file)) {
            throw new IOException('KBART file is empty or missing.')
        }

        if (file.length() > maximumSize) {
            throw new IOException('KBART file exceeds maximum allowed size.')
        }

        if (expectedLength >= 0L && file.length() != expectedLength) {
            throw new EOFException("Incomplete KBART file. Expected ${expectedLength} bytes, received ${file.length()} bytes.")
        }
    }

    static boolean isZipFile(File file) {

        if (!file?.isFile() || file.length() < 4L) {
            return false
        }

        return file.withInputStream { InputStream input ->

            int b1 = input.read()
            int b2 = input.read()
            int b3 = input.read()
            int b4 = input.read()

            return b1 == 0x50 && b2 == 0x4B && ((b3 == 0x03 && b4 == 0x04) || (b3 == 0x05 && b4 == 0x06) || (b3 == 0x07 && b4 == 0x08))
        }
    }

    static File storeZipContentToFile(File zipFile, long maximumSize = DEFAULT_MAX_FILE_SIZE) throws IOException {

        validateFile(zipFile, -1L, maximumSize)

        File extractedFile = null

        boolean successful = false

        try {

            new ZipFile(zipFile).withCloseable { ZipFile archive ->

                List<ZipEntry> candidates = findKbartZipEntries(archive, maximumSize)

                if (!candidates) {
                    throw new IOException('No valid KBART file found in ZIP archive.')
                }

                if (candidates.size() > 1) {
                    throw new IOException('Multiple valid KBART files found in ZIP archive.')
                }

                ZipEntry entry = candidates.first()

                if (entry.size > maximumSize) {
                    throw new IOException('Uncompressed KBART file exceeds maximum allowed size.')
                }

                extractedFile = createTemporaryFile(determineFileSuffix(entry.name))

                CRC32 checksum = new CRC32()

                long extractedBytes = 0L

                archive.getInputStream(entry).withCloseable {
                    InputStream input ->

                        extractedBytes = copyStreamToFile(input, extractedFile, maximumSize, checksum)
                }

                validateFile(extractedFile, entry.size, maximumSize)

                if (entry.crc >= 0L && checksum.value != entry.crc) {

                    throw new IOException('CRC checksum verification failed.')
                }

                validateKbartFile(extractedFile, maximumSize)

                log.debug("KBART ZIP extraction completed. Size: ${extractedBytes} bytes.")
            }

            successful = true

            return extractedFile

        } finally {

            if (!successful) {
                deleteTemporaryFile(extractedFile)
            }
        }
    }


    private static Set<String> readZipEntryHeaders(InputStream input) throws IOException {

        BufferedInputStream bufferedInput = new BufferedInputStream(input, BUFFER_SIZE)

        bufferedInput.mark(4)

        byte[] bom = bufferedInput.readNBytes(4)

        bufferedInput.reset()

        String encoding = 'WINDOWS-1252'

        if (bom.length >= 3 &&
                (bom[0] & 0xFF) == 0xEF &&
                (bom[1] & 0xFF) == 0xBB &&
                (bom[2] & 0xFF) == 0xBF) {

            encoding = 'UTF-8'

        } else if (bom.length >= 2 &&
                (bom[0] & 0xFF) == 0xFF &&
                (bom[1] & 0xFF) == 0xFE) {


            encoding = 'UTF-16LE'

        } else if (bom.length >= 2 &&
                (bom[0] & 0xFF) == 0xFE &&
                (bom[1] & 0xFF) == 0xFF) {

            encoding = 'UTF-16BE'
        }

        return new BufferedReader(
                new InputStreamReader(
                        bufferedInput,
                        encoding
                )
        ).withCloseable { BufferedReader reader ->

            return readKbartHeaders(reader)
        }
    }

    static Set<String> getKbartHeaders(File file, String encoding = null) throws IOException {

        if (!isNonEmptyFile(file)) {

            return [] as Set<String>
        }

        String fileEncoding = encoding ?: validateEncoding(file)

        if (!ALLOWED_ENCODINGS.contains(fileEncoding)) {

            throw new IOException("Unsupported KBART file encoding: ${fileEncoding}.")
        }

        return file.withInputStream { InputStream input ->

            def decoder = Charset.forName(fileEncoding)
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)

            new BufferedReader(
                    new InputStreamReader(input, decoder)
            ).withCloseable { BufferedReader reader ->

                return readKbartHeaders(reader)
            }
        }
    }


    private static Set<String> readKbartHeaders(Reader reader) throws IOException {

        String headerLine = readFirstNonEmptyLine(reader)

        if (!headerLine) {

            return [] as Set<String>
        }

        String delimiter = getDelimiter(headerLine)

        if (!delimiter) {

            throw new IOException('Unable to determine KBART file delimiter.')
        }

        String[] columns = headerLine.split(Pattern.quote(delimiter), -1)

        Set<String> headers = new LinkedHashSet<>()

        for (String column : columns) {

            checkInterrupted()

            String normalizedHeader = normalizeKbartHeader(column)

            if (!normalizedHeader) {
                continue
            }

            headers.add(normalizedHeader)
        }

        return headers
    }


    private static boolean containsRequiredHeaders(Set<String> headers) {

        return headers?.containsAll(REQUIRED_KBART_HEADERS) ?: false
    }


    static void validateKbartFile(File file, long maximumSize = DEFAULT_MAX_FILE_SIZE) throws IOException {

        checkInterrupted()

        validateFile(file, -1L, maximumSize)

        String encoding = validateEncoding(file)

        Set<String> headers = getKbartHeaders(file, encoding)

        Set<String> missingHeaders = REQUIRED_KBART_HEADERS.findAll {!headers.contains(it)} as Set<String>

        if (missingHeaders) {

            throw new IOException('Missing required KBART columns: ' + missingHeaders.join(', '))
        }

        checkInterrupted()
    }


    static File prepareKbartFile(File file, long maximumSize = DEFAULT_MAX_FILE_SIZE) throws IOException {

        checkInterrupted()

        validateFile(file, -1L, maximumSize)

        if (isZipFile(file)) {

            return storeZipContentToFile(file, maximumSize)
        }

        validateKbartFile(file, maximumSize)

        return file
    }

    static void moveDownloadedFile(Path source, Path target) throws IOException {

        try {

            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)

        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {

            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }


    static void checkInterrupted() throws InterruptedIOException {

        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException('KBART file processing interrupted.')
        }
    }

    static String determineEncoding(File file) throws IOException {

        if (!isNonEmptyFile(file)) {
            throw new IOException('KBART file is empty or missing.')
        }

        checkInterrupted()

        byte[] bom = file.withInputStream { InputStream input ->
            input.readNBytes(4)
        }

        int bytesRead = bom.length

        // UTF-32 is not supported.
        if (bytesRead >= 4 &&
                (
                        ((bom[0] & 0xFF) == 0xFF &&
                                (bom[1] & 0xFF) == 0xFE &&
                                (bom[2] & 0xFF) == 0x00 &&
                                (bom[3] & 0xFF) == 0x00) ||
                                ((bom[0] & 0xFF) == 0x00 &&
                                        (bom[1] & 0xFF) == 0x00 &&
                                        (bom[2] & 0xFF) == 0xFE &&
                                        (bom[3] & 0xFF) == 0xFF)
                )) {

            return 'UTF-32'
        }

        // UTF-8 BOM
        if (bytesRead >= 3 &&
                (bom[0] & 0xFF) == 0xEF &&
                (bom[1] & 0xFF) == 0xBB &&
                (bom[2] & 0xFF) == 0xBF) {

            return 'UTF-8'
        }

        // UTF-16 LE BOM
        if (bytesRead >= 2 &&
                (bom[0] & 0xFF) == 0xFF &&
                (bom[1] & 0xFF) == 0xFE) {

            return 'UTF-16LE'
        }

        // UTF-16 BE BOM
        if (bytesRead >= 2 &&
                (bom[0] & 0xFF) == 0xFE &&
                (bom[1] & 0xFF) == 0xFF) {

            return 'UTF-16BE'
        }

        if (isValidUtf8(file)) {

            return 'UTF-8'
        }

        checkInterrupted()

        String detectedEncoding

        file.withInputStream { InputStream input ->

            detectedEncoding = UniversalDetector.detectCharset(input)
        }

        checkInterrupted()

        return normalizeEncoding(detectedEncoding)
    }


    private static boolean isValidUtf8(File file) {

        def decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)

        try {

            file.withInputStream { InputStream input ->

                new InputStreamReader(input, decoder).withCloseable {
                    Reader reader ->

                        char[] buffer = new char[65536]

                        while (reader.read(buffer) != -1) {

                            KbartFileToolkit.checkInterrupted()
                        }
                }
            }

            return true

        } catch (CharacterCodingException ignored) {

            return false
        }
    }


    private static String normalizeEncoding(String encoding) {

        if (!encoding) {
            return null
        }

        String normalized =
                encoding.trim().toUpperCase(Locale.ROOT)

        switch (normalized) {

            case 'UTF8':
            case 'UTF-8':
            case 'ASCII':
            case 'US-ASCII':
                return 'UTF-8'

            case 'CP1252':
            case 'WINDOWS-1252':
                return 'WINDOWS-1252'

            case 'UTF16LE':
            case 'UTF-16LE':
                return 'UTF-16LE'

            case 'UTF16BE':
            case 'UTF-16BE':
                return 'UTF-16BE'

            default:
                return normalized
        }
    }

    static String getDelimiter(String line) {

        if (!line?.trim()) {
            return null
        }

        String normalizedLine = line.replaceFirst(/^\uFEFF/, '')

        List<String> delimiters = [
                '\t',
                ',',
                ';'
        ]

        String bestDelimiter = null

        int maximumCount = 0

        for (String delimiter : delimiters) {

            int count = normalizedLine.count(delimiter)

            if (count > maximumCount) {

                maximumCount = count

                bestDelimiter = delimiter
            }
        }

        return bestDelimiter
    }

    static char resolveKbartDelimiter(String delimiter) {

        if (delimiter == '\\t') {
            return '\t' as char
        }

        if (!(delimiter in ['\t', ',', ';'])) {

            throw new IllegalArgumentException('Invalid or unsupported KBART delimiter.')
        }

        return delimiter.charAt(0)
    }

    static String normalizeKbartHeader(String header) {

        if (header == null) {
            return null
        }

        String normalized = header
                .replaceFirst(/^\uFEFF/, '')
                .replace('\u0000', '')
                .trim()
                .toLowerCase(Locale.ROOT)

   /*     if (normalized == 'superceding_publication_title_id') {

            return 'superseding_publication_title_id'
        }*/

        return normalized ?: null
    }

    static String validateEncoding(File file) throws IOException {

        String encoding = determineEncoding(file)

        if (!encoding || !ALLOWED_ENCODINGS.contains(encoding)) {

            throw new IOException(
                    "Unsupported KBART file encoding: " +
                            "${encoding ?: 'unknown'}. " +
                            "Allowed encodings: " +
                            ALLOWED_ENCODINGS.join(', ')
            )
        }

        return encoding
    }

    static String readFirstNonEmptyLine(Reader reader) throws IOException {

        StringBuilder line = new StringBuilder()

        int value

        while ((value = reader.read()) != -1) {

            checkInterrupted()

            if (value == 10 || value == 13) {

                String currentLine = line.toString().replaceFirst(/^\uFEFF/, '')

                if (currentLine.trim()) {

                    return currentLine
                }

                line.setLength(0)

                continue
            }

            if (line.length() >= MAX_HEADER_LENGTH) {

                throw new IOException('KBART header exceeds maximum allowed length.')
            }

            line.append((char) value)
        }

        String remainingLine = line.toString().replaceFirst(/^\uFEFF/, '')

        return remainingLine.trim() ? remainingLine : null
    }

    static String readFirstNonEmptyLine(File file, String encoding) throws IOException {

        return file.withInputStream { InputStream input ->

            def decoder = Charset.forName(encoding)
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)

            new BufferedReader(
                    new InputStreamReader(input, decoder)
            ).withCloseable { BufferedReader reader ->

                return readFirstNonEmptyLine(reader)
            }
        }
    }

    private static List<ZipEntry> findKbartZipEntries(ZipFile archive, long maximumSize = DEFAULT_MAX_FILE_SIZE) throws IOException {

        if (archive.size() > MAX_ZIP_ENTRIES) {

            throw new IOException('ZIP archive contains too many entries.')
        }

        List<ZipEntry> candidates = []

        Enumeration<? extends ZipEntry> entries = archive.entries()

        while (entries.hasMoreElements()) {

            checkInterrupted()

            ZipEntry entry = entries.nextElement()

            if (entry.directory || entry.size == 0L) {

                continue
            }

            String entryName = entry.name.replace('\\', '/')

            List<String> pathParts = entryName.tokenize('/')

            if (!pathParts) {

                continue
            }

            if (pathParts.any {

                it.startsWith('.') || it.startsWith('~') || it.equalsIgnoreCase('__MACOSX')

            }) {

                continue
            }

            String fileName = pathParts.last().toLowerCase(Locale.ROOT)

            if (!SUPPORTED_FILE_EXTENSIONS.any {

                fileName.endsWith(it)

            }) {

                continue
            }

            if (entry.size > maximumSize) {

                log.debug('Ignoring ZIP entry exceeding maximum file size.')

                continue
            }

            boolean valid = false

            try {

                archive.getInputStream(entry).withCloseable {

                    InputStream input ->
                        Set<String> headers = readZipEntryHeaders(input)
                        valid = containsRequiredHeaders(headers)
                }

            } catch (InterruptedIOException e) {

                throw e

            } catch (IOException e) {

                log.debug("Ignoring invalid KBART ZIP entry: ${e.message}")

                continue
            }

            if (valid) {

                candidates.add(entry)

                if (candidates.size() > 1) {

                    break
                }
            }
        }

        return candidates
    }
}
