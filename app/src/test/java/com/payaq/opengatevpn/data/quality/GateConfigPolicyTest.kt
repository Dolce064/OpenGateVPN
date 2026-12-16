package com.payaq.opengatevpn.data.quality

import org.junit.Assert.*
import org.junit.Test

class GateConfigPolicyTest {
    private val fixture = """
        client
        dev tun
        proto tcp
        remote example.invalid 443
        resolv-retry infinite
        nobind
        persist-key
        persist-tun
        cipher AES-128-CBC
        auth SHA1
        auth-user-pass
        verb 3
        <ca>
        -----BEGIN CERTIFICATE-----
        Zml4dHVyZQ==
        -----END CERTIFICATE-----
        </ca>
    """.trimIndent()

    @Test fun normalDirectorySyntaxAccepted() {
        assertTrue(GateConfigPolicy.accepts(fixture))
        assertTrue(GateConfigPolicy.accepts("\uFEFF" + fixture.replace("\n", "\r\n")))
        assertTrue(GateConfigPolicy.accepts(fixture.replace("proto tcp", "proto udp")))
    }

    @Test fun unknownAndFileBackedOptionsRejected() {
        for (option in listOf("unknown-directive", "auth-user-pass password.txt", "ca certificate.pem",
            "config nested.conf", "route-nopull", "cipher none", "auth none", "tls-version-min 1.0")) {
            assertFalse(option, GateConfigPolicy.accepts(fixture + "\n" + option))
        }
    }

    @Test fun malformedAndAmbiguousProfilesRejected() {
        assertFalse(GateConfigPolicy.accepts(fixture.replace("remote example.invalid 443", "remote example.invalid 0")))
        assertFalse(GateConfigPolicy.accepts(fixture.replace("client", "\"client\"")))
        assertFalse(GateConfigPolicy.accepts(fixture.replace("</ca>", "")))
        assertFalse(GateConfigPolicy.accepts(fixture.replace("Zml4dHVyZQ==", "<connection>")))
        assertFalse(GateConfigPolicy.accepts(fixture + "\u0000"))
        assertFalse(GateConfigPolicy.accepts(fixture + "\nproto udp"))
    }
}
