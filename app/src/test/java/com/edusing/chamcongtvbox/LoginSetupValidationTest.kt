package com.edusing.chamcongtvbox

import com.edusing.chamcongtvbox.domain.model.AppMode
import com.edusing.chamcongtvbox.presentation.login.LoginUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoginSetupValidationTest {

    @Test
    fun `first-time setup requires all 4 mandatory fields and rejects generic default box name`() {
        val emptyState = LoginUiState(activeMode = AppMode.PALUZZ, orgLabel = "Đơn vị")
        assertFalse(emptyState.hasAllMandatoryInfo)
        assertEquals(
            listOf("Tên Đơn vị", "Tên vị trí TV Box", "Tài khoản", "Mật khẩu"),
            emptyState.missingMandatoryFields,
        )

        val defaultBoxNameState = emptyState.copy(
            schoolOrOrgName = "Trường TH Kim Đồng",
            boxLocationName = "TV Box Chấm Công",
            username = "kimdong_admin",
            password = "Secret123",
        )
        assertFalse(defaultBoxNameState.hasAllMandatoryInfo)
        assertEquals(listOf("Tên vị trí TV Box"), defaultBoxNameState.missingMandatoryFields)

        val completeState = defaultBoxNameState.copy(boxLocationName = "Cổng Chính")
        assertTrue(completeState.hasAllMandatoryInfo)
        assertTrue(completeState.missingMandatoryFields.isEmpty())
    }
}
