package wekb.tools

import wekb.KbartSource

import java.security.MessageDigest

class FileCheck {

    private static final String HASH_ALGORITHM = 'SHA-512'

    static boolean hasFileChanged(KbartSource kbartSource, String currentHash) {

        if (!kbartSource) {
            throw new IllegalArgumentException('KBART source must not be null.')
        }

        if (!currentHash?.trim()) {
            throw new IllegalArgumentException('KBART file hash must not be empty.')
        }

        return currentHash != kbartSource.kbartFileHash
    }

    static String computeHash(File file) throws IOException {

        KbartFileToolkit.checkInterrupted()

        KbartFileToolkit.validateFile(file)

        MessageDigest digest = MessageDigest.getInstance(HASH_ALGORITHM)

        file.withInputStream { InputStream input ->

            byte[] buffer = new byte[KbartFileToolkit.BUFFER_SIZE]

            int bytesRead

            while ((bytesRead = input.read(buffer)) != -1) {

                KbartFileToolkit.checkInterrupted()

                if (bytesRead > 0) {

                    digest.update(buffer, 0, bytesRead)
                }
            }
        }

        KbartFileToolkit.checkInterrupted()

        return digest.digest().encodeHex().toString()
    }

}
