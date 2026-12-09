
package wekb.tools

import groovy.util.logging.Slf4j

import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPConnectionClosedException

import org.springframework.beans.factory.annotation.Value
import wekb.KbartSource

import javax.net.SocketFactory

import java.nio.file.Files
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException

import java.time.Duration

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

import java.util.concurrent.atomic.AtomicBoolean

@Slf4j
class FtpConnectToolKit {

    private static final String DOWNLOAD_DIRECTORY = '/tmp/wekb/kbartExportFTP'

    private static final int DEFAULT_PORT = 21

    private static final int CONNECT_TIMEOUT = 30000

    private static final int CONTROL_TIMEOUT = 120000

    private static final int DATA_TIMEOUT = 120000

    private static final int MAXIMUM_ATTEMPTS = 3

    private static final long RETRY_DELAY = 1000L

    private static final Set<Integer> RETRYABLE_REPLY_CODES = [
            421,
            425,
            426,
            450,
            451,
            452
    ].toSet().asImmutable()

    private static String allowedPortsConfiguration = "21,2121"

    private static int downloadTimeoutSeconds = 600

    private static class FtpEndpoint {

        String host

        int port = DEFAULT_PORT
    }


    static class FtpStatusException extends IOException {

        final int replyCode

        FtpStatusException(String message, int replyCode) {
            super("${message} FTP reply code: ${replyCode}.")
            this.replyCode = replyCode
        }
    }


    static class FtpSecurityException extends IOException {

        FtpSecurityException(String message) {
            super(message)
        }
    }


    static class FtpDownloadException extends IOException {

        FtpDownloadException(String message, Throwable cause) {
            super(message, cause)
        }
    }


    static class FtpDownloadTimeoutException extends IOException {

        FtpDownloadTimeoutException(String message) {
            super(message)
        }

        FtpDownloadTimeoutException(String message, Throwable cause) {
            super(message, cause)
        }
    }

    private static class DownloadContext implements Closeable {

        final int timeoutSeconds

        final long startTime = System.nanoTime()

        final AtomicBoolean timedOut = new AtomicBoolean(false)

        final AtomicBoolean closed = new AtomicBoolean(false)

        private final Set<Socket> sockets = new LinkedHashSet<>()

        private final ScheduledExecutorService scheduler

        private final ScheduledFuture<?> timeoutTask


        DownloadContext(int timeoutSeconds) {

            if (timeoutSeconds <= 0) {

                throw new IllegalStateException('Invalid FTP download timeout configuration.')
            }

            this.timeoutSeconds = timeoutSeconds

            scheduler = Executors.newSingleThreadScheduledExecutor(
                    { Runnable runnable ->

                        Thread thread = new Thread(runnable, 'wekb-ftp-download-timeout')

                        thread.daemon = true

                        return thread

                    } as java.util.concurrent.ThreadFactory
            )

            timeoutTask = scheduler.schedule(
                    { expire() } as Runnable,
                    timeoutSeconds,
                    TimeUnit.SECONDS
            )
        }


        String getTimeoutMessage() {

            return "FTP download exceeded the maximum " +
                    "duration of ${timeoutSeconds} seconds."
        }


        long getRemainingMillis() {

            long elapsedNanos = System.nanoTime() - startTime

            long timeoutNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds)

            long remainingNanos = timeoutNanos - elapsedNanos

            if (remainingNanos <= 0L) {

                expire()

                return 0L
            }

            return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)
            )
        }


        boolean isTimedOut() {

            return timedOut.get() || getRemainingMillis() <= 0L
        }


        void checkTimeout() throws IOException {

            if (isTimedOut()) {

                throw new FtpDownloadTimeoutException(getTimeoutMessage())
            }

            if (closed.get()) {

                throw new IOException('FTP download context is closed.')
            }

            KbartFileToolkit.checkInterrupted()
        }


        int limitTimeout(int configuredTimeout) throws IOException {

            checkTimeout()

            long remaining = getRemainingMillis()

            if (remaining <= 0L) {

                throw new FtpDownloadTimeoutException(getTimeoutMessage())
            }

            return (int) Math.max(1L, Math.min((long) configuredTimeout, remaining)
            )
        }


        synchronized void registerSocket(Socket socket) throws IOException {

            if (!socket) {

                throw new IllegalArgumentException('No FTP socket defined.')
            }

            if (closed.get() || timedOut.get()) {

                closeSocket(socket)

                throw new FtpDownloadTimeoutException(getTimeoutMessage())
            }

            // Remove sockets already closed by FTPClient.
            sockets.removeAll { Socket existing ->

                existing.isClosed()
            }

            sockets.add(socket)

            checkTimeout()
        }


        private void expire() {

            if (closed.get()) {
                return
            }

            timedOut.set(true)

            closeRegisteredSockets()
        }


        private void closeRegisteredSockets() {

            List<Socket> registeredSockets

            synchronized (this) {

                registeredSockets = new ArrayList<Socket>(sockets)

                sockets.clear()
            }

            for (Socket socket : registeredSockets) {

                closeSocket(socket)
            }
        }


        private static void closeSocket(Socket socket) {

            try {

                socket?.close()

            } catch (IOException ignored) {

                // Socket may already be closed.
            }
        }


        @Override
        void close() {

            if (!closed.compareAndSet(false, true)) {
                return
            }

            timeoutTask?.cancel(false)

            closeRegisteredSockets()

            scheduler.shutdownNow()
        }
    }

    private static class TrackingSocketFactory extends SocketFactory {

        private final DownloadContext context

        private final InetAddress allowedAddress

        private final int connectTimeout


        TrackingSocketFactory(DownloadContext context, InetAddress allowedAddress, int connectTimeout) {

            this.context = context

            this.allowedAddress = allowedAddress

            this.connectTimeout = connectTimeout
        }


        @Override
        Socket createSocket() throws IOException {

            context.checkTimeout()

            Socket socket = new Socket(Proxy.NO_PROXY)

            try {

                context.registerSocket(socket)

                return socket

            } catch (Exception e) {

                try {
                    socket.close()
                } catch (IOException ignored) {
                }

                throw e
            }
        }


        @Override
        Socket createSocket(String host, int port) throws IOException {

            return connectSocket(resolveAllowedAddress(host), port, null, 0)
        }


        @Override
        Socket createSocket(String host, int port, InetAddress localAddress, int localPort) throws IOException {

            return connectSocket(resolveAllowedAddress(host), port, localAddress, localPort)
        }


        @Override
        Socket createSocket(InetAddress address, int port) throws IOException {

            return connectSocket(address, port, null, 0)
        }


        @Override
        Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {

            return connectSocket(address, port, localAddress, localPort)
        }


        private InetAddress resolveAllowedAddress(String host) throws IOException {

            context.checkTimeout()

            InetAddress[] addresses = HttpConnectToolkit.resolveAndValidateHost(host)

            if (!addresses.any { InetAddress address ->

                allowedAddress.equals(address)

            }) {

                throw new FtpSecurityException('Unexpected FTP data connection address.')
            }

            return allowedAddress
        }


        private Socket connectSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {

            context.checkTimeout()

            if (!allowedAddress.equals(address)) {

                throw new FtpSecurityException('Unexpected FTP socket destination.')
            }

            Socket socket = createSocket()

            boolean successful = false

            try {

                if (localAddress != null || localPort != 0) {

                    socket.bind(new InetSocketAddress(localAddress, localPort))
                }

                socket.connect(new InetSocketAddress(address, port), context.limitTimeout(connectTimeout))

                context.checkTimeout()

                successful = true

                return socket

            } finally {

                if (!successful) {

                    try {
                        socket.close()
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }


    private static Set<Integer> getAllowedFtpPorts() {

        String configuration = allowedPortsConfiguration?.trim()

        // Empty configuration blocks all FTP control ports.
        if (!configuration) {

            return Collections.emptySet()
        }

        Set<Integer> ports = new LinkedHashSet<>()

        for (String value : configuration.split(',', -1)) {

            String portValue = value.trim()

            if (!(portValue ==~ /\d{1,5}/)) {

                throw new IllegalStateException('Invalid FTP port allowlist configuration.')
            }

            int port = Integer.parseInt(portValue)

            if (port < 1 || port > 65535) {

                throw new IllegalStateException('Invalid port in FTP port allowlist.')
            }

            ports.add(port)
        }

        return ports
    }


    private static void validateFtpPort(int port) throws FtpSecurityException {

        if (!getAllowedFtpPorts().contains(port)) {
            throw new FtpSecurityException("FTP connection blocked: Port ${port} is not allowed.")
        }
    }


    static File ftpConnectAndGetFile(KbartSource kbartSource) throws Exception {

        File targetFile = null

        boolean successful = false

        try {

            KbartFileToolkit.checkInterrupted()

            if (!kbartSource) {
                throw new IllegalArgumentException('No KBART source defined.')
            }

            String remotePath = buildRemotePath(kbartSource.ftpDirectory, kbartSource.ftpFileName)

            targetFile = KbartFileToolkit.createTemporaryFile(KbartFileToolkit.determineFileSuffix(kbartSource.ftpFileName), DOWNLOAD_DIRECTORY)

            downloadFile(kbartSource.ftpServerUrl, kbartSource.ftpUsername, kbartSource.ftpPassword, remotePath, targetFile)

            successful = true

            return targetFile

        } catch (Exception e) {

            restoreInterruptFlag(e)

            if (isInterrupted(e) || e instanceof FtpDownloadException) {
                throw e
            }

            throw new FtpDownloadException(getFtpErrorMessage(e), e
            )

        } finally {

            if (!successful) {
                KbartFileToolkit.deleteTemporaryFile(targetFile)
            }
        }
    }


    private static File downloadFile(String server, String username, String password, String remotePath, File targetFile) throws Exception {

        DownloadContext context = new DownloadContext(downloadTimeoutSeconds)

        try {

            return downloadFileInternal(server, username, password, remotePath, targetFile, context)

        } catch (Exception e) {

            restoreInterruptFlag(e)

            if (isInterrupted(e)) {
                throw e
            }

            if (context.isTimedOut() && !(e instanceof FtpDownloadTimeoutException)) {
                throw new FtpDownloadTimeoutException(context.getTimeoutMessage(), e)
            }

            throw e

        } finally {

            context.close()
        }
    }

    private static File downloadFileInternal(String server, String username, String password, String remotePath, File targetFile, DownloadContext context) throws Exception {

        context.checkTimeout()

        FtpEndpoint endpoint = parseEndpoint(server)

        validateFtpPort(endpoint.port)

        validateCredentials(username, password)

        validateRemotePath(remotePath)

        if (!targetFile) {
            throw new IllegalArgumentException('No local FTP target file defined.')
        }

        targetFile = targetFile.absoluteFile

        Files.createDirectories(targetFile.parentFile.toPath())

        for (int attempt = 1; attempt <= MAXIMUM_ATTEMPTS; attempt++) {

            context.checkTimeout()

            File temporaryFile = null

            try {

                temporaryFile = KbartFileToolkit.createTemporaryFile('.part', targetFile.parentFile.absolutePath)

                log.debug("Downloading FTP file from ${endpoint.host}:${endpoint.port}. Attempt ${attempt} of ${MAXIMUM_ATTEMPTS}. Remaining time: ${context.getRemainingMillis()} ms.")

                executeDownload(endpoint, username, password, remotePath, temporaryFile, context)

                context.checkTimeout()

                KbartFileToolkit.validateFile(temporaryFile)

                context.checkTimeout()

                KbartFileToolkit.moveDownloadedFile(temporaryFile.toPath(), targetFile.toPath())

                log.debug("FTP download completed. Host: ${endpoint.host}, Port: ${endpoint.port}, Size: ${targetFile.length()} bytes.")

                return targetFile

            } catch (Exception e) {

                restoreInterruptFlag(e)

                if (isInterrupted(e)) {
                    throw e
                }

                if (context.isTimedOut()) {
                    throw new FtpDownloadTimeoutException(context.getTimeoutMessage(), e)
                }

                if (!isRetryable(e)) {
                    throw e
                }

                if (attempt >= MAXIMUM_ATTEMPTS) {

                    throw new FtpDownloadException("FTP download failed after " + "${attempt} attempts. " + getFtpErrorMessage(e), e)
                }

                log.debug("Temporary FTP download failure. Host: ${endpoint.host}, Port: ${endpoint.port}, Attempt: ${attempt}, Error: ${getFtpErrorMessage(e)}")

            } finally {
                KbartFileToolkit.deleteTemporaryFile(temporaryFile)
            }

            waitBeforeRetry(attempt, context)
        }

        throw new IOException('FTP download failed after maximum attempts.')
    }


    private static void waitBeforeRetry(int attempt, DownloadContext context) throws Exception {

        context.checkTimeout()

        long delay = Math.min(RETRY_DELAY * attempt, context.getRemainingMillis()
        )

        try {

            if (delay > 0L) {

                Thread.sleep(delay)
            }

        } catch (InterruptedException e) {

            Thread.currentThread().interrupt()

            throw e
        }

        context.checkTimeout()
    }

    private static FTPClient openFtpConnection(FtpEndpoint endpoint, String username, String password, DownloadContext context) throws Exception {

        context.checkTimeout()

        validateFtpPort(endpoint.port)

        validateCredentials(username, password)

        // Resolve and validate all DNS addresses.
        InetAddress[] addresses = HttpConnectToolkit.resolveAndValidateHost(endpoint.host)

        context.checkTimeout()

        if (!addresses) {

            throw new UnknownHostException('Unable to resolve FTP server hostname.')
        }

        // Connect directly to the validated IP address.
        InetAddress remoteAddress = addresses[0]

        FTPClient ftp = createFtpClient(context, remoteAddress)

        boolean loggedIn = false

        boolean successful = false

        try {

            context.checkTimeout()

            ftp.connect(remoteAddress, endpoint.port)

            context.checkTimeout()

            if (!FTPReply.isPositiveCompletion(ftp.replyCode)) {
                throw new FtpStatusException('FTP server refused connection.', ftp.replyCode)
            }

            // Verify the actual control connection peer.
            if (!remoteAddress.equals(ftp.remoteAddress)) {
                throw new FtpSecurityException('Unexpected FTP remote address.')
            }

            ftp.soTimeout = context.limitTimeout(CONTROL_TIMEOUT)

            context.checkTimeout()

            if (!ftp.login(username, password)) {
                throw new FtpStatusException('FTP authentication failed.', ftp.replyCode)
            }

            loggedIn = true

            context.checkTimeout()

            // Active FTP is intentionally not supported.
            ftp.enterLocalPassiveMode()

            ftp.soTimeout = context.limitTimeout(CONTROL_TIMEOUT)

            // Preserve the original KBART file content.
            if (!ftp.setFileType(FTP.BINARY_FILE_TYPE)) {
                throw new FtpStatusException('Unable to enable binary transfer mode.', ftp.replyCode)
            }

            context.checkTimeout()

            successful = true

            log.debug("FTP connection established. Host: ${endpoint.host}, Port: ${endpoint.port}.")

            return ftp

        } finally {

            if (!successful) {

                closeFtpConnection(ftp, loggedIn, context)
            }
        }
    }

    private static void executeDownload(FtpEndpoint endpoint, String username, String password, String remotePath, File targetFile, DownloadContext context) throws Exception {

        FTPClient ftp = null

        boolean transferCompleted = false

        try {

            context.checkTimeout()

            ftp = openFtpConnection(endpoint, username, password, context)

            context.checkTimeout()

            ftp.soTimeout = context.limitTimeout(CONTROL_TIMEOUT)

            ftp.setDataTimeout(Duration.ofMillis(context.limitTimeout(DATA_TIMEOUT)))

            InputStream input = ftp.retrieveFileStream(remotePath)

            if (input == null) {
                throw new FtpStatusException('Unable to retrieve remote FTP file.', ftp.replyCode)
            }

            input.withCloseable { InputStream stream ->

                context.checkTimeout()

                KbartFileToolkit.copyStreamToFile(stream, targetFile, KbartFileToolkit.DEFAULT_MAX_FILE_SIZE)
            }

            context.checkTimeout()

            ftp.soTimeout = context.limitTimeout(CONTROL_TIMEOUT)

            // The FTP server must confirm successful transfer.
            if (!ftp.completePendingCommand()) {
                throw new FtpStatusException('FTP server did not confirm successful transfer.', ftp.replyCode)
            }

            context.checkTimeout()

            transferCompleted = true

        } finally {

            closeFtpConnection(ftp, transferCompleted, context)
        }
    }


    private static FTPClient createFtpClient(DownloadContext context, InetAddress remoteAddress) throws IOException {

        context.checkTimeout()

        FTPClient ftp = new FTPClient()

        // Track control and data sockets for timeout handling.
        ftp.setSocketFactory(new TrackingSocketFactory(context, remoteAddress, CONNECT_TIMEOUT))

        ftp.setConnectTimeout(context.limitTimeout(CONNECT_TIMEOUT))

        ftp.setDefaultTimeout(context.limitTimeout(CONTROL_TIMEOUT))

        ftp.setDataTimeout(Duration.ofMillis(context.limitTimeout(DATA_TIMEOUT)))

        ftp.setBufferSize(KbartFileToolkit.BUFFER_SIZE)

        ftp.setControlEncoding('UTF-8')

        ftp.setAutodetectUTF8(true)

        ftp.setUseEPSVwithIPv4(true)

        ftp.setIpAddressFromPasvResponse(false)

        ftp.setRemoteVerificationEnabled(true)

        return ftp
    }


    private static void closeFtpConnection(FTPClient ftp, boolean logout, DownloadContext context) {

        if (!ftp) {
            return
        }

        try {

            if (ftp.isConnected() && logout && !context.isTimedOut() && !Thread.currentThread().isInterrupted()) {

                ftp.soTimeout = context.limitTimeout(CONTROL_TIMEOUT)

                ftp.logout()
            }

        } catch (IOException e) {

            log.debug("FTP logout failed: ${e.class.simpleName}")

        } finally {

            try {

                ftp.disconnect()

            } catch (IOException e) {

                log.debug("FTP disconnect failed: ${e.class.simpleName}")
            }
        }
    }

    private static FtpEndpoint parseEndpoint(String server) {

        String value = server?.trim()

        if (!value) {

            throw new IllegalArgumentException('No FTP server defined.')
        }

        if (!value.contains('://')) {

            value = "ftp://${value}"
        }

        URI uri

        try {

            uri = new URI(value)

        } catch (URISyntaxException e) {

            throw new IllegalArgumentException('Invalid FTP server address.', e)
        }

        if (!uri.scheme?.equalsIgnoreCase('ftp') ||
                !uri.host ||
                uri.rawUserInfo != null ||
                uri.rawQuery != null ||
                uri.rawFragment != null ||
                (uri.path && uri.path != '/')) {

            throw new IllegalArgumentException('Invalid FTP server address.')
        }

        int port = uri.port == -1 ? DEFAULT_PORT : uri.port

        if (port < 1 || port > 65535) {

            throw new IllegalArgumentException('Invalid FTP server port.')
        }

        return new FtpEndpoint(host: uri.host, port: port
        )
    }


    private static void validateCredentials(String username, String password) {

        if (!username?.trim()) {

            throw new IllegalArgumentException('No FTP username defined.')
        }

        if (password == null) {

            throw new IllegalArgumentException('No FTP password defined.')
        }

        validateCommandArgument(username)

        validateCommandArgument(password)
    }


    private static String buildRemotePath(String directory, String fileName) {

        if (!fileName?.trim()) {
            throw new IllegalArgumentException('No remote FTP file name defined.')
        }

        String remoteDirectory = directory ?: '/'

        String remotePath = remoteDirectory.endsWith('/') ? remoteDirectory + fileName : remoteDirectory + '/' + fileName

        validateRemotePath(remotePath)

        return remotePath
    }


    private static void validateRemotePath(String remotePath) {

        if (!remotePath?.trim()) {

            throw new IllegalArgumentException('No remote FTP file path defined.')
        }

        validateCommandArgument(remotePath)
    }


    private static void validateCommandArgument(String value) {

        if (value?.contains('\r') || value?.contains('\n') || value?.contains('\u0000')) {

            throw new IllegalArgumentException('Invalid FTP command argument.')
        }
    }



    private static boolean isRetryable(Exception e) {

        if (isInterrupted(e)) {
            return false
        }

        if (e instanceof FtpSecurityException ||
                e instanceof HttpConnectToolkit.BlockedUrlException ||
                e instanceof FtpDownloadTimeoutException ||
                e instanceof FtpDownloadException ||
                e instanceof UnknownHostException ||
                e instanceof IllegalArgumentException ||
                e instanceof IllegalStateException) {

            return false
        }

        if (e instanceof FtpStatusException) {

            return RETRYABLE_REPLY_CODES.contains(e.replyCode)
        }

        return e instanceof SocketTimeoutException ||
                e instanceof SocketException ||
                e instanceof EOFException ||
                e instanceof FTPConnectionClosedException
    }


    static String getFtpErrorMessage(Throwable e) {

        if (isInterrupted(e)) {

            return 'FTP download interrupted.'
        }

        if (!e) {

            return 'Unknown FTP error.'
        }

        if (e instanceof FtpDownloadTimeoutException) {

            return e.message ?:
                    'Maximum FTP download duration exceeded.'
        }

        if (e instanceof FtpDownloadException) {

            return e.message ?: 'FTP download failed.'
        }

        if (e instanceof FtpSecurityException) {

            return e.message ?: 'FTP connection blocked.'
        }

        if (e instanceof HttpConnectToolkit.BlockedUrlException) {

            return 'FTP connection blocked by SSRF protection. ' +
                    'Access to non-public network addresses is prohibited.'
        }

        if (e instanceof UnknownHostException) {

            return 'Unable to resolve FTP server hostname.'
        }

        if (e instanceof SocketTimeoutException) {

            return 'FTP connection or data transfer timed out.'
        }

        if (e instanceof ConnectException) {

            return 'Unable to establish connection to FTP server.'
        }

        if (e instanceof NoRouteToHostException) {

            return 'FTP server is unreachable.'
        }

        if (e instanceof FTPConnectionClosedException) {

            return 'FTP server closed the connection unexpectedly.'
        }

        if (e instanceof EOFException) {

            return 'FTP data transfer ended unexpectedly.'
        }

        if (e instanceof FtpStatusException) {

            return getFtpReplyMessage(
                    e.replyCode,
                    e.message
            )
        }

        if (e instanceof SocketException) {

            return 'FTP network connection failed.'
        }

        if (e instanceof AccessDeniedException) {

            return 'Access to the local FTP download file was denied.'
        }

        if (e instanceof FileSystemException) {

            return 'Local file system error during FTP download.'
        }

        if (e instanceof IllegalArgumentException ||
                e instanceof IllegalStateException) {

            return e.message ?: 'Invalid FTP configuration.'
        }

        if (e instanceof IOException) {

            return e.message ?: 'FTP file processing failed.'
        }

        return "Unexpected FTP error: ${e.class.simpleName}."
    }


    private static String getFtpReplyMessage(int replyCode, String defaultMessage) {

        switch (replyCode) {

            case 421:
                return 'FTP service unavailable. (421)'

            case 425:
                return 'Unable to open FTP data connection. (425)'

            case 426:
                return 'FTP data transfer aborted. (426)'

            case 450:
                return 'Remote FTP file temporarily unavailable. (450)'

            case 451:
                return 'FTP server encountered a local processing error. (451)'

            case 452:
                return 'FTP server has insufficient storage space. (452)'

            case 500:
                return 'FTP server rejected the command. (500)'

            case 501:
                return 'Invalid FTP command arguments. (501)'

            case 502:
                return 'FTP command is not implemented. (502)'

            case 503:
                return 'Invalid FTP command sequence. (503)'

            case 504:
                return 'FTP command parameter is not implemented. (504)'

            case 530:
                return 'FTP authentication failed. (530)'

            case 532:
                return 'FTP account authorization required. (532)'

            case 550:
                return 'Remote FTP file unavailable or access denied. (550)'

            case 551:
                return 'FTP server reported an invalid file type. (551)'

            case 552:
                return 'FTP storage allocation exceeded. (552)'

            case 553:
                return 'Remote FTP file name is not allowed. (553)'

            default:
                return defaultMessage ?:
                        "FTP server returned reply code ${replyCode}."
        }
    }


    private static boolean isInterrupted(Throwable e) {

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


    private static void restoreInterruptFlag(Throwable e) {

        if (isInterrupted(e)) {

            Thread.currentThread().interrupt()
        }
    }


   static boolean ftpConnectionTest(String server, String username, String password) {

        FTPClient ftp = null

        DownloadContext context = null

        try {

            KbartFileToolkit.checkInterrupted()

            // Limit connection tests to a maximum of 60 seconds.
            context = new DownloadContext(Math.min(downloadTimeoutSeconds, 60))

            FtpEndpoint endpoint = parseEndpoint(server)

            ftp = openFtpConnection(endpoint, username, password, context)

            context.checkTimeout()

            return true

        } catch (Exception e) {

            restoreInterruptFlag(e)

            String message = context?.isTimedOut() && !isInterrupted(e) ? context.getTimeoutMessage() : getFtpErrorMessage(e)

            log.warn("FTP connection test failed: ${message}")

            return false

        } finally {

            try {

                if (context) {

                    closeFtpConnection(ftp, true, context)
                }

            } finally {

                context?.close()
            }
        }
    }
}
