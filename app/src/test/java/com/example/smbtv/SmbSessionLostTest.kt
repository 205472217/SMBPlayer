package com.example.smbtv

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.common.SMBRuntimeException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SmbSessionLostTest {

    private fun api(status: NtStatus, cause: Throwable? = null) =
        SMBApiException(status.getValue(), SMB2MessageCommandCode.SMB2_CREATE, "failed", cause)

    @Test
    fun transportFailuresCountAsLostSession() {
        assertTrue(Smb.isSessionLost(SMBRuntimeException("DiskShare has already been closed")))
        assertTrue(Smb.isSessionLost(IOException("SMB read timed out")))
        assertTrue(Smb.isSessionLost(api(NtStatus.STATUS_NETWORK_SESSION_EXPIRED)))
        assertTrue(Smb.isSessionLost(api(NtStatus.STATUS_CONNECTION_DISCONNECTED)))
        assertTrue(Smb.isSessionLost(IOException("wrapped", api(NtStatus.STATUS_USER_SESSION_DELETED))))
    }

    @Test
    fun serverVerdictsAreNotRetried() {
        assertFalse(Smb.isSessionLost(api(NtStatus.STATUS_ACCESS_DENIED)))
        assertFalse(Smb.isSessionLost(api(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND)))
        assertFalse(Smb.isSessionLost(api(NtStatus.STATUS_SHARING_VIOLATION)))
        // The status nested in an API error decides, not the wrapper around it.
        assertFalse(Smb.isSessionLost(RuntimeException("open failed", api(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND))))
    }
}
