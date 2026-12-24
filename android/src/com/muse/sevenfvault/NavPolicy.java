package com.muse.sevenfvault;

/** Layered back-navigation policy (pure logic, unit-tested).
 *  Sub-screens pop one level; bottom-nav tabs return to the vault home;
 *  only the vault home (and the unlock screen) exit the app. */
public final class NavPolicy {
    public enum Screen { UNLOCK, DOWNLOAD, MAIN_VAULT, MAIN_TOTP, MAIN_GENERATOR, MAIN_SETTINGS, DETAIL, EDIT, DECODE }
    public enum BackAction { EXIT, EXIT_CONFIRM, TO_UNLOCK, TO_VAULT_TAB, TO_MAIN, TO_DETAIL, TO_EDIT_RETURN, TO_SETTINGS_TAB }

    private NavPolicy() {}

    public static BackAction backAction(Screen screen) {
        switch (screen) {
            case UNLOCK: return BackAction.EXIT;
            case DOWNLOAD: return BackAction.TO_UNLOCK;
            case MAIN_VAULT: return BackAction.EXIT_CONFIRM;
            case MAIN_TOTP:
            case MAIN_GENERATOR:
            case MAIN_SETTINGS: return BackAction.TO_VAULT_TAB;
            case DETAIL: return BackAction.TO_MAIN;
            case EDIT: return BackAction.TO_EDIT_RETURN;
            case DECODE: return BackAction.TO_SETTINGS_TAB;
            default: return BackAction.TO_MAIN;
        }
    }
}
