package com.valstats.admin;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

class AdminViewResourcesTest {
    @Test
    void packagesAdminTemplatesOnTheClasspath() {
        ClassLoader classLoader = AdminViewResourcesTest.class.getClassLoader();
        assertNotNull(classLoader.getResource("views/admin/login.html"));
        assertNotNull(classLoader.getResource("views/admin/dashboard.html"));
    }
}
