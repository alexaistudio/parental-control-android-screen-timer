package dev.tvtimer.app;

import android.view.KeyEvent;
import android.view.View;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class AppLanguageTest {
    @Test
    public void dpadRoundTripSkipsHiddenAndBusyTargets() {
        class FocusTarget extends View {
            boolean shown = true;
            boolean enabled = true;
            int visits;
            FocusTarget() { super(null); }
            @Override public boolean isShown() { return shown; }
            @Override public boolean isEnabled() { return enabled; }
            @Override public boolean requestFocus(int direction, android.graphics.Rect previous) {
                visits++;
                return true;
            }
        }
        FocusTarget target = new FocusTarget();
        int up = KeyEvent.KEYCODE_DPAD_UP;
        int down = KeyEvent.KEYCODE_DPAD_DOWN;
        assertTrue(LanguageSwitcherView.moveFocus(KeyEvent.ACTION_DOWN, down, down, target));
        assertTrue(LanguageSwitcherView.moveFocus(KeyEvent.ACTION_DOWN, up, up, target));
        assertFalse(LanguageSwitcherView.moveFocus(KeyEvent.ACTION_UP, down, down, target));
        assertFalse(LanguageSwitcherView.moveFocus(KeyEvent.ACTION_DOWN, up, down, target));
        target.enabled = false;
        assertFalse(LanguageSwitcherView.moveFocus(KeyEvent.ACTION_DOWN, down, down, target));
        target.enabled = true;
        target.shown = false;
        assertFalse(LanguageSwitcherView.moveFocus(KeyEvent.ACTION_DOWN, down, down, target));
        assertEquals(2, target.visits);
    }

    @Test
    public void supportsRussianAndEnglishOnly() {
        assertEquals(AppLanguage.RUSSIAN, AppLanguage.normalize(AppLanguage.RUSSIAN));
        assertEquals(AppLanguage.ENGLISH, AppLanguage.normalize(AppLanguage.ENGLISH));
    }

    @Test
    public void unsupportedOrMissingLanguageFallsBackToRussian() {
        assertEquals(AppLanguage.RUSSIAN, AppLanguage.normalize(null));
        assertEquals(AppLanguage.RUSSIAN, AppLanguage.normalize("de"));
        assertEquals(AppLanguage.RUSSIAN, AppLanguage.normalize("EN"));
    }
}
