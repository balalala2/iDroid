// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

public final class PhoneDisplayTest {
    public static void main(String[] args) throws Exception {
        java.nio.file.Path root = java.nio.file.Files.createTempDirectory("phone-scale");
        java.nio.file.Path cache = root.resolve("private/var/containers/Shared/SystemGroup/"
                + "systemgroup.com.apple.mobilegestaltcache/Library/Caches/com.apple.MobileGestalt.plist");
        try {
            java.nio.file.Files.createDirectories(cache.getParent());
            for (int from : new int[]{0, 2, 3}) for (int to : new int[]{2, 3}) {
                java.nio.file.Files.write(cache, new byte[]{1});
                if (!PhoneDisplay.refreshScale(root.toFile(), from, to)
                        || java.nio.file.Files.exists(cache) != (from == to))
                    throw new AssertionError(from + " -> " + to);
            }
        } finally {
            for (java.nio.file.Path p = cache; p.startsWith(root); p = p.getParent())
                java.nio.file.Files.deleteIfExists(p);
        }
        if (!new PhoneDisplay(-1, 0).standard()) throw new AssertionError();
        if (!new PhoneDisplay(390, 3).mode().equals("1170x2532")) throw new AssertionError();
        if (!new PhoneDisplay(390, 2).mode().equals("780x1688")) throw new AssertionError();
        PhoneDisplay tall = new PhoneDisplay(390, 3, false, 1200, 2670);
        if (!tall.spec().equals("1170x2604@3") || tall.standard()) throw new AssertionError(tall.spec());
        if (!new PhoneDisplay(390, 3, true, 1200, 2670).spec().equals(tall.spec()))
            throw new AssertionError("manual 3x in saver");
        if (!tall.effective(java.util.Arrays.asList("--phone-display", tall.spec())).spec().equals(tall.spec()))
            throw new AssertionError("tall override");
        if (!new PhoneDisplay(390, 3, false, 1600, 2400).standard()) throw new AssertionError("tablet fallback");
        PhoneDisplay stock = new PhoneDisplay(390, 3);
        if (stock.effective(java.util.Collections.emptyList()) != null) throw new AssertionError();
        if (!stock.effective(java.util.Arrays.asList("--phone-display", stock.spec(),
                "--phone-display", "780x1688@2")).mode().equals("780x1688")) throw new AssertionError();
        try {
            stock.effective(java.util.Arrays.asList("--phone-display", "123x456@2"));
            throw new AssertionError();
        } catch (IllegalArgumentException expected) { }
        // Dynamic Island (iPhone 14 Pro 1179x2556, subtype 2556)
        PhoneDisplay island = PhoneDisplay.island();
        if (!island.island || island.standard() || !island.mode().equals("1179x2556")
                || island.scale != 3 || island.islandSubType != PhoneDisplay.SUBTYPE_14PRO)
            throw new AssertionError("island " + island.spec());
        if (!java.util.Arrays.equals(island.kernelArgs(), new String[]{"--panel", "1179x2556@460"}))
            throw new AssertionError("island args");
        if (island.effective(java.util.Collections.emptyList()) != island) throw new AssertionError("island effective");
        if (island.effective(java.util.Arrays.asList("--panel", "1170x2532@460")) != null)
            throw new AssertionError("island explicit panel");
        // Dynamic Island Pro 1:1 (Xiaomi 18 Pro Max 1206x2622, subtype 2622)
        PhoneDisplay islandPro = PhoneDisplay.islandPro();
        if (!islandPro.island || islandPro.standard() || !islandPro.mode().equals("1206x2622")
                || islandPro.scale != 3 || islandPro.islandSubType != PhoneDisplay.SUBTYPE_PRO_1TO1)
            throw new AssertionError("islandPro " + islandPro.spec());
        if (!java.util.Arrays.equals(islandPro.kernelArgs(), new String[]{"--panel", "1206x2622@460"}))
            throw new AssertionError("islandPro args");
        if (islandPro.effective(java.util.Collections.emptyList()) != islandPro)
            throw new AssertionError("islandPro effective");
        // Dynamic Island Pro 1:1 Smooth 2x (Xiaomi 18 Pro Max 804x1748, subtype 2622)
        PhoneDisplay islandPro2x = PhoneDisplay.islandPro2x();
        if (!islandPro2x.island || islandPro2x.standard() || !islandPro2x.mode().equals("804x1748")
                || islandPro2x.scale != 2 || islandPro2x.islandSubType != PhoneDisplay.SUBTYPE_PRO_1TO1)
            throw new AssertionError("islandPro2x " + islandPro2x.spec());
        if (!java.util.Arrays.equals(islandPro2x.kernelArgs(), new String[]{"--panel", "804x1748@307"}))
            throw new AssertionError("islandPro2x args");
        if (islandPro2x.effective(java.util.Collections.emptyList()) != islandPro2x)
            throw new AssertionError("islandPro2x effective");
        for (int w : PhoneDisplay.WIDTHS) {
            for (int side : new int[]{2600, 2670, 2800, 2801}) {
                PhoneDisplay other = new PhoneDisplay(w, 3, false, 1200, side);
                PhoneDisplay base = new PhoneDisplay(390, 3, false, 1200, side);
                if (!base.effective(java.util.Arrays.asList("--phone-display", other.spec())).spec().equals(other.spec()))
                    throw new AssertionError(other.spec());
                if (side > 2800 && !other.spec().equals(new PhoneDisplay(w, 3).spec()))
                    throw new AssertionError("above 21:9");
            }
            PhoneDisplay fast = new PhoneDisplay(w, 2), full = new PhoneDisplay(w, 3);
            if (fast.height * 3 != full.height * 2 || fast.width * 3 != full.width * 2
                    || full.height % 2 != 0 || full.width % 2 != 0) throw new AssertionError(w);
            for (boolean saving : new boolean[]{false, true}) {
                PhoneDisplay auto = new PhoneDisplay(w, PhoneDisplay.AUTO, saving);
                if (auto.quality != PhoneDisplay.AUTO || !auto.spec().equals((saving ? fast : full).spec()))
                    throw new AssertionError(auto.spec());
                if (!new PhoneDisplay(w, 3, saving).spec().equals(full.spec())
                        || !new PhoneDisplay(w, 2, saving).spec().equals(fast.spec()))
                    throw new AssertionError("manual");
                if (auto.effective(java.util.Arrays.asList("--panel", "1170x2532@460")) != null)
                    throw new AssertionError("explicit panel");
                PhoneDisplay forced = saving ? full : fast;
                if (!auto.effective(java.util.Arrays.asList("--phone-display", forced.spec()))
                        .spec().equals(forced.spec())) throw new AssertionError("override");
                if ((auto.effective(java.util.Collections.emptyList()) == null) != (w == 390 && !saving))
                    throw new AssertionError("standard");
            }
            for (PhoneDisplay p : new PhoneDisplay[]{fast, full})
                System.out.println(p.mode() + "@" + p.scale);
        }
    }
}
