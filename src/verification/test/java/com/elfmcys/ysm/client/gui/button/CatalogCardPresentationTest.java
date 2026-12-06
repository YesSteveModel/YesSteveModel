package com.elfmcys.ysm.client.gui.button;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.junit.jupiter.api.Assertions.assertEquals;

class CatalogCardPresentationTest {
    @ParameterizedTest
    @CsvSource({"true, true, true, false, false, MODEL", "false, true, true, false, false, IMAGE",
        "false, false, true, true, false, PREPARING", "false, false, false, true, false, ABSENT",
        "false, false, false, false, false, IDLE", "false, false, true, true, true, FAILED"})
    void cardSurfaceUsesMatchingInstallationAndObservedImageOutcome(boolean installed, boolean image, boolean preparing,
        boolean absent, boolean failed, CatalogModelCardState.Presentation expected) {
        assertEquals(expected, CatalogModelCardState.Presentation.resolve(installed, image, preparing, absent, failed));
    }
}
