package io.github.vaquarkhan.aegis.engine.catalog;

import static io.github.vaquarkhan.aegis.engine.catalog.ResourceRule.hygiene;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HygieneTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "foo..bar",
            "a/b..c/d",
            "report..2026.pdf",
            "dots...inside",
            "..leading",
            "trailing..",
            "a/..hidden/file",
            "a/file../b",
            "a.b.c"
    })
    void allowsDottedNamesThatAreNotTraversalSegments(String value) {
        assertNull(hygiene(value), () -> "Expected allowed: " + value);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "..",
            "../secret",
            "a/../b",
            "a/..",
            "..\\secret",
            "a\\..\\b",
            "a\\..",
            "a/..\\b",
            "a\\../b",
            "//..//",
            "a/b/../../c"
    })
    void deniesRealParentTraversalSegments(String value) {
        assertEquals("resource value contains '..' path segment", hygiene(value));
    }
}