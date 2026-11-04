package com.ureka.content

import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** 레포 공통 프로브 경로. k8s liveness, readiness가 인증 없이 읽는다. */
class ProbeTest : IntegrationTest() {
    @Test
    fun `healthz와 readyz는 인증 없이 200이다`() {
        assertEquals(200, page("/healthz").first)
        assertEquals(200, page("/readyz").first)
        assertEquals(200, page("/actuator/health").first)
    }
}
