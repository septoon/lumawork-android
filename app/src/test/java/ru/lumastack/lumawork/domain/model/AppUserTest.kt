package ru.lumastack.lumawork.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUserTest {
    @Test
    fun `legacy admin session keeps existing sections without editorial permissions`() {
        val user = AppUser(
            id = "1",
            email = "admin@example.com",
            role = "admin",
            adminPermissions = null,
        )

        assertEquals(AdminPermission.entries.filterNot { it.rawValue.startsWith("news.") }.toSet(), user.adminPermissionSet)
    }

    @Test
    fun `explicit admin permissions are respected`() {
        val user = AppUser(
            id = "1",
            email = "admin@example.com",
            role = "admin",
            adminPermissions = listOf("users.view"),
        )

        assertTrue(user.can(AdminPermission.ViewUsers))
        assertFalse(user.can(AdminPermission.DeleteUsers))
    }

    @Test
    fun `explicit publishing implies view while preserving edit as a separate grant`() {
        val user = AppUser("1", "admin@example.test", "admin", listOf("news.publish"))
        assertTrue(user.can(AdminPermission.ViewNews))
        assertTrue(user.can(AdminPermission.PublishNews))
        assertFalse(user.can(AdminPermission.EditNews))
    }

    @Test
    fun `ordinary user never gets admin permissions`() {
        val user = AppUser(
            id = "1",
            email = "user@example.com",
            role = "user",
            adminPermissions = listOf("users.view"),
        )

        assertTrue(user.adminPermissionSet.isEmpty())
    }
}

