package com.mystipixel.royalbank.gui;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MenuDragTest {

    @Test
    void dragOverMenuSlotsIsBlocked() {
        assertTrue(BankGui.touchesTop(Set.of(10, 11), 54));
        assertTrue(BankGui.touchesTop(Set.of(0), 27));
    }

    @Test
    void dragThatAlsoReachesTheMenuIsBlocked() {
        assertTrue(BankGui.touchesTop(Set.of(26, 30, 31), 27));
    }

    @Test
    void dragInsideThePlayerInventoryIsAllowed() {
        assertFalse(BankGui.touchesTop(Set.of(27, 28, 40), 27));
        assertFalse(BankGui.touchesTop(Set.of(54, 89), 54));
    }
}
