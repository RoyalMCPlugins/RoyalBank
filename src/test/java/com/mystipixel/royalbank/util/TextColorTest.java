package com.mystipixel.royalbank.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TextColorTest {

    @Test
    void readsCodesAndHexColours() {
        assertEquals("§aPaid §x§f§f§8§8§0§0§l50", Text.color("&aPaid &#FF8800&l50"));
    }

    @Test
    void leavesOtherAmpersandsAlone() {
        assertEquals("Swords & Shields &#nothex", Text.color("Swords & Shields &#nothex"));
        assertEquals("", Text.color(null));
    }
}
