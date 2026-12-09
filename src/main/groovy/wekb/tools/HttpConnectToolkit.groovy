package wekb.tools

import groovy.util.logging.Slf4j

import javax.net.ssl.SSLException
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.regex.Matcher
import java.util.regex.Pattern

@Slf4j
class HttpConnectToolkit {

    static final String DATESTAMP_REGEX = /(?<!\d)(\d{4}([-_.\/]?)\d{2}\2\d{2})(?!\d)/

    private static final Pattern DATESTAMP_PATTERN = Pattern.compile(DATESTAMP_REGEX)

    private static final Map<String, DateTimeFormatter> DATE_FORMATTERS = [
            '-': DateTimeFormatter.ofPattern('uuuu-MM-dd'),
            '_': DateTimeFormatter.ofPattern('uuuu_MM_dd'),
            '.': DateTimeFormatter.ofPattern('uuuu.MM.dd'),
            '/': DateTimeFormatter.ofPattern('uuuu/MM/dd'),
            '' : DateTimeFormatter.ofPattern('uuuuMMdd')
    ].collectEntries { String separator, DateTimeFormatter formatter ->
        [(separator): formatter.withResolverStyle(ResolverStyle.STRICT)]
    }.asImmutable()

    private static final Map<String, String> DATESTAMP_PLACEHOLDERS = [
            '{YYYY_MM_DD}': '_',
            '{YYYY-MM-DD}': '-',
            '{YYYY.MM.DD}': '.',
            '{YYYY/MM/DD}': '/',
            '{YYYYMMDD}'  : ''
    ].asImmutable()

    private static final String DEFAULT_PROTOCOL = 'http'

    private static final String USER_AGENT = 'Mozilla/5.0 (compatible; wekb)'

    private static final int CONNECT_TIMEOUT = 5000
    private static final int READ_TIMEOUT = 10000

    private static final int DOWNLOAD_CONNECT_TIMEOUT = 30000
    private static final int DOWNLOAD_READ_TIMEOUT = 120000

    private static final int MAXIMUM_REDIRECTS = 5

    private static final Set<String> ALLOWED_PROTOCOLS = ['http', 'https'].toSet().asImmutable()

    private static final Set<Integer> REDIRECT_CODES = [301, 302, 303, 307, 308].toSet().asImmutable()

    private static final Set<Integer> RETRYABLE_CODES = [408, 500, 502, 503, 504].toSet().asImmutable()

    static class HttpStatusException extends IOException {

        final int statusCode

        HttpStatusException(int statusCode) {

            super("Server returned HTTP response code: ${statusCode}")

            this.statusCode = statusCode
        }
    }

    static class BlockedUrlException extends IOException {

        BlockedUrlException(String message) {
            super(message)
        }
    }

    private static class DateStampMatch {

        LocalDate date

        DateTimeFormatter formatter

        int start

        int end
    }

    static String normalizeUrl(String url) {

        return url?.trim()?.replace(' ', '%20')
    }

    static URL buildUrl(String str) {

        String value = normalizeUrl(str)

        if (!value) {
            return null
        }

        try {

            URI uri = new URI(value)

            if (!uri.scheme || !ALLOWED_PROTOCOLS.contains(uri.scheme.toLowerCase(Locale.ROOT)) || !uri.host || uri.rawUserInfo != null || uri.port > 65535 || uri.port == 0) {

                return null
            }

            return uri.toURL()

        } catch (URISyntaxException | MalformedURLException | IllegalArgumentException ignored) {

            log.debug('Invalid URL syntax.')

            return null
        }
    }

    static URL getURLWithProtocol(String str) {

        String value = normalizeUrl(str)

        if (!value) {
            return null
        }

        if (value.startsWith('//')) {

            value = "${DEFAULT_PROTOCOL}:${value}"

        } else if (!(value ==~ /(?is)^[a-z][a-z0-9+.-]*:\/\/.*/)) {

            value = "${DEFAULT_PROTOCOL}://${value}"
        }

        return buildUrl(value)
    }

    private static LocalDate parseDateStamp(String value, DateTimeFormatter formatter) {

        if (!value || !formatter) {
            return null
        }

        try {

            return LocalDate.parse(value, formatter)

        } catch (DateTimeParseException ignored) {

            return null
        }
    }

    private static DateStampMatch findDateStamp(String url) {

        if (!url?.trim()) {
            return null
        }

        Matcher matcher = DATESTAMP_PATTERN.matcher(url)

        DateStampMatch result = null

        while (matcher.find()) {

            String value = matcher.group(1)

            String separator = matcher.group(2)

            DateTimeFormatter formatter = DATE_FORMATTERS.get(separator)

            LocalDate date = parseDateStamp(value, formatter)

            if (date != null) {

                result = new DateStampMatch(
                        date: date,
                        formatter: formatter,
                        start: matcher.start(1),
                        end: matcher.end(1)
                )
            }
        }

        return result
    }

    static LocalDate getDateFromUrl(String url) {
        return findDateStamp(url)?.date
    }

    static boolean containsDateStamp(String url) {
        return findDateStamp(url) != null
    }

    static boolean containsDateStampPlaceholder(String url) {

        if (!url) {
            return false
        }

        return DATESTAMP_PLACEHOLDERS.keySet().any {
            String placeholder -> url.contains(placeholder)
        }
    }

    static boolean isDynamicUrl(String url) {
        return containsDateStampPlaceholder(url) || containsDateStamp(url)
    }

    static List<URL> getUpdateUrlList(String url, LocalDate from) {

        return getUpdateUrlList(url, from, LocalDate.now())
    }

    static List<URL> getUpdateUrlList(String url, LocalDate from, LocalDate lastDate) {

        String normalizedUrl = normalizeUrl(url)

        if (!normalizedUrl || !from || !lastDate || from.isAfter(lastDate)) {

            return []
        }

        String prefix

        String suffix

        DateTimeFormatter formatter

        String placeholder = DATESTAMP_PLACEHOLDERS.keySet().find { String value -> normalizedUrl.contains(value)}

        if (placeholder) {

            int index = normalizedUrl.indexOf(placeholder)

            prefix = normalizedUrl.substring(0, index)

            suffix = normalizedUrl.substring(index + placeholder.length())

            formatter = DATE_FORMATTERS.get(DATESTAMP_PLACEHOLDERS.get(placeholder))

        } else {

            DateStampMatch dateStamp = findDateStamp(normalizedUrl)

            if (!dateStamp) {
                return []
            }

            prefix = normalizedUrl.substring(0, dateStamp.start)

            suffix = normalizedUrl.substring(dateStamp.end)

            formatter = dateStamp.formatter
        }

        List<URL> result = []

        LocalDate date = from

        while (true) {

            String urlString = prefix + date.format(formatter) + suffix

            URL generatedUrl = getURLWithProtocol(urlString)

            if (generatedUrl) {
                result.add(generatedUrl)
            }

            if (date == lastDate) {
                break
            }

            date = date.plusDays(1)
        }

        return result
    }

    static void validateRemoteUrl(URL url) {

        if (!url || !buildUrl(url.toExternalForm())) {

            throw new IllegalArgumentException(
                    'Invalid HTTP or HTTPS URL.'
            )
        }

        resolveAndValidateHost(url.host)
    }

    static InetAddress[] resolveAndValidateHost(String host) {

        if (!host?.trim()) {

            throw new IllegalArgumentException('No remote host defined.')
        }

        InetAddress[] addresses = InetAddress.getAllByName(host)

        if (!addresses) {

            throw new UnknownHostException('Unable to resolve remote host.')
        }

        for (InetAddress address : addresses) {

            if (isBlockedAddress(address)) {

                throw new BlockedUrlException('Access to non-public network addresses is prohibited.')
            }
        }

        return addresses
    }

    private static boolean isBlockedAddress(InetAddress address) {

        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress() || address.isMulticastAddress()) {

            return true
        }

        byte[] bytes = address.address

        if (address instanceof Inet4Address) {

            int first = bytes[0] & 0xFF
            int second = bytes[1] & 0xFF
            int third = bytes[2] & 0xFF

            return first == 0 ||
                    first == 10 ||
                    first == 127 ||
                    first >= 224 ||

                    // Shared address space
                    (first == 100 &&
                            second >= 64 && second <= 127) ||

                    // Link-local
                    (first == 169 && second == 254) ||

                    // Private network
                    (first == 172 &&
                            second >= 16 && second <= 31) ||

                    (first == 192 && second == 168) ||

                    // Special-purpose networks
                    (first == 192 && second == 0 && third == 0) ||
                    (first == 192 && second == 0 && third == 2) ||
                    (first == 192 && second == 88 && third == 99) ||

                    // Benchmarking
                    (first == 198 && second in [18, 19]) ||

                    // Documentation
                    (first == 198 && second == 51 && third == 100) ||
                    (first == 203 && second == 0 && third == 113)
        }

        if (address instanceof Inet6Address) {

            int first = bytes[0] & 0xFF
            int second = bytes[1] & 0xFF
            int third = bytes[2] & 0xFF
            int fourth = bytes[3] & 0xFF

            // Restrict IPv6 to global unicast addresses.
            if ((first & 0xE0) != 0x20) {
                return true
            }

            // Block 6to4 transition addresses.
            if (first == 0x20 && second == 0x02) {
                return true
            }

            // Block Teredo addresses.
            if (first == 0x20 &&
                    second == 0x01 &&
                    third == 0x00 &&
                    fourth == 0x00) {

                return true
            }

            // Block documentation addresses.
            if (first == 0x20 &&
                    second == 0x01 &&
                    third == 0x0D &&
                    fourth == 0xB8) {

                return true
            }

            return false
        }

        return true
    }

    static HttpURLConnection openConnection(URL url, String method = 'HEAD', int connectTimeout = CONNECT_TIMEOUT, int readTimeout = READ_TIMEOUT, boolean partialContent = false) {

        if (!(method in ['HEAD', 'GET'])) {

            throw new IllegalArgumentException('Only HEAD and GET requests are supported.')
        }

        validateRemoteUrl(url)

        HttpURLConnection connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY)

        connection.connectTimeout = connectTimeout

        connection.readTimeout = readTimeout

        connection.instanceFollowRedirects = false

        connection.useCaches = false

        connection.requestMethod = method

        connection.setRequestProperty('User-Agent', USER_AGENT)

        connection.setRequestProperty('Accept-Encoding', 'identity')

        if (method == 'GET' && partialContent) {

            connection.setRequestProperty('Range', 'bytes=0-0')
        }

        return connection
    }

    static HttpURLConnection resolveRedirects(HttpURLConnection connection, int maximumRedirects) {

        if (!connection) {
            return null
        }

        HttpURLConnection current = connection

        Set<String> visitedUrls = new HashSet<>()

        int redirects = 0

        try {

            if (maximumRedirects < 0) {

                throw new IllegalArgumentException('Maximum redirects must not be negative.')
            }

            validateRemoteUrl(current.URL)

            current.instanceFollowRedirects = false

            String method = current.requestMethod

            if (!(method in ['HEAD', 'GET'])) {

                throw new ProtocolException('Unsupported redirect request method.')
            }

            // Read request settings before connecting.
            boolean partialContent = current.getRequestProperty('Range') == 'bytes=0-0'

            int connectTimeout = current.connectTimeout

            int readTimeout = current.readTimeout

            while (true) {

                String currentUrl = current.URL.toExternalForm()

                if (!visitedUrls.add(currentUrl)) {

                    throw new ProtocolException('Redirect loop detected.')
                }

                int responseCode = current.responseCode

                if (!REDIRECT_CODES.contains(responseCode)) {

                    return current
                }

                if (redirects >= maximumRedirects) {

                    throw new ProtocolException('Maximum number of redirects exceeded.')
                }

                String location = current.getHeaderField('Location')

                if (!location?.trim()) {

                    throw new ProtocolException('Redirect response without Location header.')
                }

                URL redirectUrl

                try {

                    redirectUrl = new URL(current.URL, location.trim())

                } catch (MalformedURLException ignored) {

                    throw new ProtocolException('Invalid redirect target.')
                }

                if (!buildUrl(redirectUrl.toExternalForm())) {

                    throw new ProtocolException('Invalid HTTP or HTTPS redirect target.')
                }

                // Do not allow HTTPS to HTTP downgrades.
                if (current.URL.protocol.equalsIgnoreCase('https') &&
                        redirectUrl.protocol.equalsIgnoreCase('http')) {

                    throw new ProtocolException('HTTPS to HTTP redirect is prohibited.')
                }

                log.debug("Following redirect ${redirects + 1} " +
                                "from ${current.URL.host} " +
                                "to ${redirectUrl.host}")

                HttpURLConnection next = openConnection(redirectUrl, method, connectTimeout, readTimeout, partialContent)

                current.disconnect()

                current = next

                redirects++
            }

        } catch (Exception e) {

            current.disconnect()

            throw e
        }
    }

    static HttpURLConnection openDownloadConnection(URL url, int connectTimeout = DOWNLOAD_CONNECT_TIMEOUT, int readTimeout = DOWNLOAD_READ_TIMEOUT) {

        HttpURLConnection connection = openConnection(url, 'GET', connectTimeout, readTimeout, false)

        return resolveRedirects(connection, MAXIMUM_REDIRECTS)
    }

    static boolean isRetryableDownloadError(Exception e) {

        if (e instanceof HttpStatusException) {

            return RETRYABLE_CODES.contains(e.statusCode)
        }

        if (e instanceof BlockedUrlException ||
                e instanceof UnknownHostException ||
                e instanceof SSLException ||
                e instanceof ProtocolException ||
                e instanceof InterruptedException) {

            return false
        }

        return e instanceof SocketTimeoutException ||
                e instanceof SocketException ||
                e instanceof EOFException
    }

    private static LocalDate toLocalDate(Date date) {

        return date?.toInstant()?.atZone(ZoneId.systemDefault())?.toLocalDate()
    }


    //-------------------------------------------------------------------------------------------------------------------------------------------


    static List<URL> buildKbartUrlCandidates(String sourceUrl, String lastUpdateUrl, Date lastRun, Date sourceDate) {

        sourceUrl = normalizeUrl(sourceUrl)
        lastUpdateUrl = normalizeUrl(lastUpdateUrl)

        if (!sourceUrl) {
            return []
        }

        Map<String, URL> candidates = new LinkedHashMap<>()

        boolean containsPlaceholder = containsDateStampPlaceholder(sourceUrl)

        // Generate URL candidates, newest first.
        List<URL> generatedUrls = getUpdateUrls(sourceUrl, lastRun, sourceDate)

        generatedUrls.reverse().each { URL url ->
            addUrlCandidate(candidates, url)
        }

        // Use the last successfully processed URL as fallback.
        if (lastUpdateUrl && !containsDateStampPlaceholder(lastUpdateUrl)) {

            addUrlCandidate(candidates, getURLWithProtocol(lastUpdateUrl))
        }

        // Use the original source URL as final fallback.
        if (!containsPlaceholder) {

            addUrlCandidate(candidates, getURLWithProtocol(sourceUrl))
        }

        return new ArrayList<URL>(candidates.values())
    }


    static List<URL> getUpdateUrls(String url, Date lastProcessingDate, Date packageCreationDate) {

        String normalizedUrl = normalizeUrl(url)

        if (!normalizedUrl) {
            return []
        }

        if (!isDynamicUrl(normalizedUrl)) {

            URL validUrl = getURLWithProtocol(normalizedUrl)

            return validUrl ? [validUrl] : []
        }

        LocalDate fromDate = toLocalDate(lastProcessingDate) ?: getDateFromUrl(normalizedUrl) ?: toLocalDate(packageCreationDate)

        if (!fromDate) {
            return []
        }

        return getUpdateUrlList(normalizedUrl, fromDate, LocalDate.now())
    }


    private static void addUrlCandidate(Map<String, URL> candidates, URL url) {

        if (url) {

            candidates.putIfAbsent(url.toExternalForm(), url)
        }
    }




}
