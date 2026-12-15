// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** The phone's logical size and the pixels drawn per point, fixed for one boot. */
final class PhoneDisplay {
    static final String PREFS = "phone-display", WIDTH = "points", SCALE = "scale";
    /** Settings' Dynamic Island (experimental): boolean for legacy toggle, or mode string ("off", "pro_1to1", "14pro"). */
    static final String ISLAND = "island";
    static final String ISLAND_MODE = "island-mode";
    static final String ISLAND_OFF = "off";
    /** iPhone 16/17/18 Pro panel: 402 x 874 points at 3x (1206x2622) — 1:1 pixel match for Xiaomi 18 Pro Max (1208x2624). */
    static final String ISLAND_PRO_1TO1 = "pro_1to1";
    /** Same 402 x 874 pt 1:1 layout rendered at 2x (804x1748 @ 307 ppi): -55% GPU pixels for locked 120 FPS & cooler thermals. */
    static final String ISLAND_PRO_2X = "pro_2x";
    /** iPhone 14 Pro panel: 393 x 852 points at 3x (1179x2556), upstream PR #1412 default. */
    static final String ISLAND_14PRO = "14pro";
    static final String ISLAND_PANEL = "1179x2556@460";
    static final String ISLAND_PRO_PANEL = "1206x2622@460";
    static final String ISLAND_PRO_2X_PANEL = "804x1748@307";
    static final int SUBTYPE_14PRO = 2556;
    static final int SUBTYPE_PRO_1TO1 = 2622;
    static final int AUTO = -1;
    static final int[] WIDTHS = {320, 346, 390, 460, 520};
    private final int shortSide, longSide;
    final int points, quality, scale, width, height, islandSubType;
    final boolean island;

    PhoneDisplay(int requested, int quality) {
        this(requested, quality, false);
    }

    PhoneDisplay(int requested, int quality, boolean saving) {
        this(requested, quality, saving, 0, 0);
    }

    PhoneDisplay(int requested, int quality, boolean saving, int shortSide, int longSide) {
        this.shortSide = shortSide;
        this.longSide = longSide;
        int valid = 390;
        for (int w : WIDTHS) if (w == requested) valid = w;
        points = valid;
        this.quality = quality == AUTO || quality == 2 ? quality : 3;
        scale = this.quality == AUTO ? (saving ? 2 : 3) : this.quality;
        width = points * scale;
        // Round in points first so both backing scales have the same layout and even pixels.
        // Extend the iPhone layout on tall phones, up to 21:9. Keep the stock
        // layout on tablets, foldable inner displays and unusually long screens.
        float ratio = shortSide > 0 ? (float) longSide / shortSide : 0;
        if (ratio < 844f / 390 || ratio > 21f / 9) ratio = 844f / 390;
        height = 2 * Math.round(points * ratio / 2) * scale;
        island = false;
        islandSubType = 0;
    }

    private PhoneDisplay(boolean pro1to1, int backingScale) {
        shortSide = 0;
        longSide = 0;
        points = pro1to1 ? 402 : 393;
        quality = scale = (pro1to1 && backingScale == 2) ? 2 : 3;
        width = points * scale;
        height = (pro1to1 ? 874 : 852) * scale;
        island = true;
        islandSubType = pro1to1 ? SUBTYPE_PRO_1TO1 : SUBTYPE_14PRO;
    }

    /** Dynamic Island display: iPhone 14 Pro (1179x2556, subtype 2556). */
    static PhoneDisplay island() { return new PhoneDisplay(false, 3); }

    /** Dynamic Island Pro 1:1 Sharp display: 1206x2622 @ 3x (subtype 2622), matching Xiaomi 18 Pro Max (1208x2624). */
    static PhoneDisplay islandPro() { return new PhoneDisplay(true, 3); }

    /** Dynamic Island Pro 1:1 Smooth display: 804x1748 @ 2x (subtype 2622), -55% GPU load for locked 120 FPS. */
    static PhoneDisplay islandPro2x() { return new PhoneDisplay(true, 2); }

    /** Pure-Java resolver so host unit tests (PhoneDisplayTest) compile without android.jar. */
    static String resolveIslandMode(String mode, boolean legacyOn) {
        if (ISLAND_PRO_1TO1.equals(mode) || ISLAND_PRO_2X.equals(mode)
                || ISLAND_14PRO.equals(mode) || ISLAND_OFF.equals(mode)) return mode;
        return legacyOn ? ISLAND_PRO_1TO1 : ISLAND_OFF;
    }

    static PhoneDisplay fromIslandMode(String mode) {
        if (ISLAND_PRO_2X.equals(mode)) return islandPro2x();
        if (ISLAND_PRO_1TO1.equals(mode)) return islandPro();
        if (ISLAND_14PRO.equals(mode)) return island();
        return null;
    }

    String spec() { return mode() + "@" + scale; }

    /** ikernel's options for this display: island panels use --panel directly. */
    String[] kernelArgs() {
        if (island) {
            if (islandSubType == SUBTYPE_PRO_1TO1) {
                return new String[]{"--panel", scale == 2 ? ISLAND_PRO_2X_PANEL : ISLAND_PRO_PANEL};
            }
            return new String[]{"--panel", ISLAND_PANEL};
        }
        return new String[]{"--phone-display", spec()};
    }

    PhoneDisplay effective(java.util.List<String> args) {
        int i = args.lastIndexOf("--phone-display");
        if (island) return i < 0 && !args.contains("--panel") ? this : new PhoneDisplay(390, 3).effective(args);
        if (i < 0 && args.contains("--panel")) return null;
        if (i < 0) return standard() ? null : this;
        if (i + 1 < args.size()) {
            for (int w : WIDTHS) for (int s = 2; s <= 3; s++) {
                PhoneDisplay candidate = new PhoneDisplay(w, s);
                if (candidate.spec().equals(args.get(i + 1))) return candidate;
                candidate = new PhoneDisplay(w, s, false, shortSide, longSide);
                if (candidate.spec().equals(args.get(i + 1))) return candidate;
            }
        }
        throw new IllegalArgumentException("Invalid --phone-display");
    }

    // MobileGestalt saves the scale from /chosen across boots, even when the panel
    // has changed. Drop just its generated cache before launchd starts any clients.
    static boolean refreshScale(java.io.File root, int previous, int scale) {
        if (previous == scale) return true;
        java.io.File cache = new java.io.File(root, "private/var/containers/Shared/SystemGroup/"
                + "systemgroup.com.apple.mobilegestaltcache/Library/Caches/com.apple.MobileGestalt.plist");
        return cache.delete() || !cache.exists();
    }

    boolean standard() { return !island && width == 1170 && height == 2532; }
    String mode() { return width + "x" + height; }
}
