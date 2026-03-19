package com.droidrun.tunnel

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Locates and validates the cloudflared binary.
 */
object TunnelInstaller {
    private const val TAG = "TunnelInstaller"
    private const val BINARY_NAME = "libcloudflared.so"

    /**
     * Ensures the cloudflared binary is available and executable.
     * 
     * @param context Application context
     * @return The binary file ready to execute
     * @throws TunnelInstallException if the binary cannot be found or made executable
     */
    fun ensureBinary(context: Context): File {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val binaryFile = File(nativeLibDir, BINARY_NAME)

        Log.d(TAG, "Looking for cloudflared binary at: ${binaryFile.absolutePath}")

        // Verify file exists
        if (!binaryFile.exists()) {
            throw TunnelInstallException(
                "cloudflared binary not found at ${binaryFile.absolutePath}. " +
                "Make sure libcloudflared.so is included in the jniLibs directory."
            )
        }

        // Verify and set executable permission
        if (!binaryFile.canExecute()) {
            Log.d(TAG, "Setting executable permission on cloudflared binary")
            try {
                val process = Runtime.getRuntime().exec("chmod 755 ${binaryFile.absolutePath}")
                val exitCode = process.waitFor()
                if (exitCode != 0) {
                    throw TunnelInstallException(
                        "Failed to set executable permission on cloudflared binary. Exit code: $exitCode"
                    )
                }
            } catch (e: Exception) {
                if (e is TunnelInstallException) throw e
                throw TunnelInstallException(
                    "Failed to set executable permission on cloudflared binary: ${e.message}",
                    e
                )
            }

            // Verify permission was set
            if (!binaryFile.canExecute()) {
                throw TunnelInstallException(
                    "cloudflared binary is not executable after chmod"
                )
            }
        }

        Log.d(TAG, "cloudflared binary ready at: ${binaryFile.absolutePath}")
        return binaryFile
    }
}

/**
 * Exception thrown when cloudflared binary installation or validation fails.
 */
class TunnelInstallException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)
