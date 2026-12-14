package de.swlegende.friends.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StatusContentFilterTest {

    @Test
    void allowsNormalAndColoredStatuses() {
        assertFalse(StatusContentFilter.isBlocked("&4&lSWLegende.de"));
        assertFalse(StatusContentFilter.isBlocked("&aSuche Mate für BedWars!"));
        assertFalse(StatusContentFilter.isBlocked("&bOnline &7| &eSkyWars"));
        assertFalse(StatusContentFilter.isBlocked("Nightmare Mode"));
        assertFalse(StatusContentFilter.isBlocked("Class 10A — Guten Abend"));
        assertFalse(StatusContentFilter.isBlocked("8800 Coins gesammelt"));
        assertFalse(StatusContentFilter.isBlocked(""));
    }

    @Test
    void blocksHateRacismExtremismAndBypasses() {
        assertTrue(StatusContentFilter.isBlocked("Heil Hitler"));
        assertTrue(StatusContentFilter.isBlocked("h e i l  h i t l e r"));
        assertTrue(StatusContentFilter.isBlocked("&4N&ci&eg&ag&be&dr"));
        assertTrue(StatusContentFilter.isBlocked("n1gg3r"));
        assertTrue(StatusContentFilter.isBlocked("n.i.g.g.e.r"));
        assertTrue(StatusContentFilter.isBlocked("Ausländer raus!"));
        assertTrue(StatusContentFilter.isBlocked("卐"));
        assertTrue(StatusContentFilter.isBlocked("kys"));
        assertTrue(StatusContentFilter.isBlocked("du schwuchtel"));
        assertTrue(StatusContentFilter.isBlocked("1488"));
        assertTrue(StatusContentFilter.isBlocked("sieg heil"));
    }
}
