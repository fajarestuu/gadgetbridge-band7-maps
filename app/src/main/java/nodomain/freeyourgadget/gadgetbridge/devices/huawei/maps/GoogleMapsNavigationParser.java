/*  Copyright (C) 2024-2026 Gadgetbridge contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps;

import androidx.annotation.Nullable;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec;

/**
 * Pure parser and state normalizer for Google Maps navigation notifications (ID & EN locales).
 */
public final class GoogleMapsNavigationParser {
    private static final Pattern DISTANCE_PATTERN = Pattern.compile(
            "(\\d+(?:[.,]\\d+)?)\\s*(km|m|mi|yd|ft)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern TIME_PATTERN = Pattern.compile("\\b(\\d{1,2}[:.]\\d{2})\\b");

    private GoogleMapsNavigationParser() {}

    public static final class NavState {
        public final String distanceText;
        public final double distanceMeters;
        public final String instruction;
        public final String roadName;
        public final String eta;
        public final String remainingSummary;
        public final int action;
        public final boolean active;

        public NavState(String distanceText,
                        double distanceMeters,
                        String instruction,
                        String roadName,
                        String eta,
                        String remainingSummary,
                        int action,
                        boolean active) {
            this.distanceText = distanceText != null ? distanceText.trim() : "";
            this.distanceMeters = distanceMeters;
            this.instruction = instruction != null ? instruction.trim() : "";
            this.roadName = roadName != null ? roadName.trim() : "";
            this.eta = eta != null ? eta.trim() : "";
            this.remainingSummary = remainingSummary != null ? remainingSummary.trim() : "";
            this.action = action;
            this.active = active;
        }

        public static NavState cleared() {
            return new NavState("", Double.NaN, "", "", "", "", 0, false);
        }

        public int quantizedDistanceBucket() {
            if (Double.isNaN(distanceMeters) || distanceMeters < 0) return -1;
            if (distanceMeters <= 50) return ((int) Math.round(distanceMeters / 10.0)) * 10;
            if (distanceMeters <= 250) return ((int) Math.round(distanceMeters / 25.0)) * 25;
            if (distanceMeters <= 1000) return ((int) Math.round(distanceMeters / 50.0)) * 50;
            return ((int) Math.round(distanceMeters / 200.0)) * 200;
        }

        public String tbtDedupKey() {
            return action + "|" + instruction.toLowerCase(Locale.US) + "|" + quantizedDistanceBucket();
        }

        public String maneuverSignature() {
            return action + "|" + instruction.toLowerCase(Locale.US);
        }
    }

    public static final class SubTextParts {
        public final String eta;
        public final String remainingSummary;
        public final boolean looksLikeNavigation;

        public SubTextParts(String eta, String remainingSummary, boolean looksLikeNavigation) {
            this.eta = eta;
            this.remainingSummary = remainingSummary;
            this.looksLikeNavigation = looksLikeNavigation;
        }
    }

    public static SubTextParts parseSubText(@Nullable String rawSubText) {
        if (rawSubText == null) {
            return new SubTextParts("", "", false);
        }
        String normalized = rawSubText.replace('\u00A0', ' ').trim();
        if (normalized.isEmpty()) {
            return new SubTextParts("", "", false);
        }
        String[] parts = normalized.split("[·•]");
        for (int i = 0; i < parts.length; i++) {
            parts[i] = parts[i].trim();
        }
        if (parts.length >= 3) {
            String eta = extractEtaToken(parts[2]);
            String summary = parts[0] + " • " + parts[1];
            return new SubTextParts(eta, summary, true);
        }
        if (parts.length == 2) {
            boolean hasDistOrTime = DISTANCE_PATTERN.matcher(parts[0]).find()
                    || DISTANCE_PATTERN.matcher(parts[1]).find()
                    || parts[0].toLowerCase(Locale.US).matches(".*\\b(min|mnt|hr|jam)\\b.*");
            String eta = extractEtaToken(normalized);
            return new SubTextParts(eta, parts[0] + " • " + parts[1], hasDistOrTime);
        }
        String eta = extractEtaToken(normalized);
        boolean hasHint = DISTANCE_PATTERN.matcher(normalized).find() || !eta.isEmpty();
        return new SubTextParts(eta, hasHint ? normalized : "", hasHint);
    }

    private static String extractEtaToken(String text) {
        if (text == null) return "";
        Matcher m = TIME_PATTERN.matcher(text);
        if (m.find()) {
            return m.group(1);
        }
        String lower = text.toLowerCase(Locale.US);
        if (lower.contains("eta") || lower.contains("tiba") || lower.contains("arrive")) {
            return text.replaceAll("(?i)\\b(ETA|Tiba pukul|Tiba|Arrive)\\b", "").trim();
        }
        return "";
    }

    public static NavState fromSpec(@Nullable NavigationInfoSpec spec) {
        if (spec == null) {
            return NavState.cleared();
        }
        String dist = spec.distanceToTurn != null ? spec.distanceToTurn.trim() : "";
        String instr = spec.instruction != null ? spec.instruction.trim() : "";
        String eta = spec.ETA != null ? spec.ETA.trim() : "";
        if (dist.isEmpty() && instr.isEmpty() && eta.isEmpty() && spec.nextAction == 0) {
            return NavState.cleared();
        }
        double distMeters = parseDistanceMeters(dist);
        if (Double.isNaN(distMeters)) {
            distMeters = parseDistanceMeters(instr);
        }
        int action = spec.nextAction > 0 && spec.nextAction < 255
                ? spec.nextAction
                : inferActionFromText(instr);
        String roadName = extractRoadName(instr);
        return new NavState(dist, distMeters, instr, roadName, eta, eta, action, true);
    }

    public static double parseDistanceMeters(@Nullable String text) {
        if (text == null || text.trim().isEmpty()) return Double.NaN;
        Matcher m = DISTANCE_PATTERN.matcher(text);
        if (!m.find()) return Double.NaN;
        String numStr = m.group(1).replace(',', '.');
        String unit = m.group(2).toLowerCase(Locale.US);
        try {
            double val = Double.parseDouble(numStr);
            switch (unit) {
                case "km":
                    return val * 1000.0;
                case "m":
                    return val;
                case "mi":
                    return val * 1609.34;
                case "yd":
                    return val * 0.9144;
                case "ft":
                    return val * 0.3048;
                default:
                    return Double.NaN;
            }
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    public static int inferActionFromText(@Nullable String instruction) {
        if (instruction == null || instruction.trim().isEmpty()) {
            return NavigationInfoSpec.ACTION_CONTINUE;
        }
        String s = instruction.toLowerCase(Locale.US);
        if (s.contains("tiba") || s.contains("sampai") || s.contains("tujuan")
                || s.contains("arrived") || s.contains("destination")) {
            return NavigationInfoSpec.ACTION_FINISH;
        }
        if (s.contains("bundaran") || s.contains("roundabout") || s.contains("rotary")) {
            if (s.contains("kiri") || s.contains("left")) return NavigationInfoSpec.ACTION_ROUNDABOUT_LEFT;
            if (s.contains("kanan") || s.contains("right")) return NavigationInfoSpec.ACTION_ROUNDABOUT_RIGHT;
            return NavigationInfoSpec.ACTION_ROUNDABOUT_STRAIGHT;
        }
        if (s.contains("putar balik") || s.contains("u-turn") || s.contains("make a u")) {
            return (s.contains("kanan") || s.contains("right"))
                    ? NavigationInfoSpec.ACTION_UTURN_RIGHT
                    : NavigationInfoSpec.ACTION_UTURN_LEFT;
        }
        if (s.contains("serong kanan") || s.contains("belok sedikit ke kanan")
                || s.contains("slight right") || s.contains("slightly right")) {
            return NavigationInfoSpec.ACTION_TURN_RIGHT_SLIGHTLY;
        }
        if (s.contains("serong kiri") || s.contains("belok sedikit ke kiri")
                || s.contains("slight left") || s.contains("slightly left")) {
            return NavigationInfoSpec.ACTION_TURN_LEFT_SLIGHTLY;
        }
        if (s.contains("tetap di kanan") || s.contains("ambil kanan") || s.contains("keep right")) {
            return NavigationInfoSpec.ACTION_KEEP_RIGHT;
        }
        if (s.contains("tetap di kiri") || s.contains("ambil kiri") || s.contains("keep left")) {
            return NavigationInfoSpec.ACTION_KEEP_LEFT;
        }
        if (s.contains("kanan tajam") || s.contains("sharp right")) {
            return NavigationInfoSpec.ACTION_TURN_RIGHT_SHARPLY;
        }
        if (s.contains("kiri tajam") || s.contains("sharp left")) {
            return NavigationInfoSpec.ACTION_TURN_LEFT_SHARPLY;
        }
        if (s.contains("kanan") || s.contains("right")) {
            return NavigationInfoSpec.ACTION_TURN_RIGHT;
        }
        if (s.contains("kiri") || s.contains("left")) {
            return NavigationInfoSpec.ACTION_TURN_LEFT;
        }
        if (s.contains("bergabung") || s.contains("merge") || s.contains("exit") || s.contains("keluar")) {
            return NavigationInfoSpec.ACTION_MERGE;
        }
        return NavigationInfoSpec.ACTION_CONTINUE;
    }

    public static String actionLabelId(int action) {
        switch (action) {
            case NavigationInfoSpec.ACTION_TURN_RIGHT:
            case NavigationInfoSpec.ACTION_TURN_RIGHT_SHARPLY:
                return "KANAN";
            case NavigationInfoSpec.ACTION_TURN_RIGHT_SLIGHTLY:
            case NavigationInfoSpec.ACTION_KEEP_RIGHT:
                return "SERONG KANAN";
            case NavigationInfoSpec.ACTION_TURN_LEFT:
            case NavigationInfoSpec.ACTION_TURN_LEFT_SHARPLY:
                return "KIRI";
            case NavigationInfoSpec.ACTION_TURN_LEFT_SLIGHTLY:
            case NavigationInfoSpec.ACTION_KEEP_LEFT:
                return "SERONG KIRI";
            case NavigationInfoSpec.ACTION_UTURN_LEFT:
            case NavigationInfoSpec.ACTION_UTURN_RIGHT:
                return "PUTAR BALIK";
            case NavigationInfoSpec.ACTION_ROUNDABOUT_LEFT:
            case NavigationInfoSpec.ACTION_ROUNDABOUT_RIGHT:
            case NavigationInfoSpec.ACTION_ROUNDABOUT_STRAIGHT:
            case NavigationInfoSpec.ACTION_ROUNDABOUT_UTURN:
                return "BUNDARAN";
            case NavigationInfoSpec.ACTION_FINISH:
                return "TIBA";
            case NavigationInfoSpec.ACTION_MERGE:
                return "MASUK JALUR";
            case NavigationInfoSpec.ACTION_OFFROUTE:
                return "RUTE ULANG";
            default:
                return "LURUS";
        }
    }

    public static String extractRoadName(@Nullable String instruction) {
        if (instruction == null) return "";
        String trimmed = instruction.trim();
        String lower = trimmed.toLowerCase(Locale.US);
        String[] markers = {" masuk ke ", " menuju ", " toward ", " towards ", " onto ", " ke ", " di ", " on "};
        for (String marker : markers) {
            int idx = lower.indexOf(marker);
            if (idx >= 0) {
                String candidate = trimmed.substring(idx + marker.length()).trim();
                if (!candidate.isEmpty()) return candidate;
            }
        }
        return trimmed;
    }

    private static final Pattern COMPASS_PATTERN = Pattern.compile(
            "(?i)\\b(?:ke\\s+arah|arah|menuju(?:\\s+ke)?|head(?:ing)?|go)\\s+"
                    + "(timur\\s+laut|tenggara|barat\\s+daya|barat\\s+laut|utara|timur|selatan|barat"
                    + "|north\\s*-?\\s*east|south\\s*-?\\s*east|south\\s*-?\\s*west|north\\s*-?\\s*west"
                    + "|north|east|south|west)\\b"
    );

    /**
     * Parses explicit initial compass bearing phrases like "Ke arah barat" or "Head northeast".
     * Returns Double.NaN if no explicit heading direction phrase is present.
     */
    public static double inferCompassBearingDeg(@Nullable String text) {
        if (text == null || text.trim().isEmpty()) return Double.NaN;
        Matcher m = COMPASS_PATTERN.matcher(text.trim());
        if (!m.find()) return Double.NaN;
        String dir = m.group(1).toLowerCase(Locale.US).replace("-", " ").replaceAll("\\s+", " ").trim();
        switch (dir) {
            case "utara":
            case "north":
                return 0.0;
            case "timur laut":
            case "north east":
            case "northeast":
                return 45.0;
            case "timur":
            case "east":
                return 90.0;
            case "tenggara":
            case "south east":
            case "southeast":
                return 135.0;
            case "selatan":
            case "south":
                return 180.0;
            case "barat daya":
            case "south west":
            case "southwest":
                return 225.0;
            case "barat":
            case "west":
                return 270.0;
            case "barat laut":
            case "north west":
            case "northwest":
                return 315.0;
            default:
                return Double.NaN;
        }
    }

    /** Normalizes Indonesian & English street names for matching Google Maps instructions against OSM tags. */
    public static String normalizeRoadName(@Nullable String name) {
        if (name == null) return "";
        String s = name.toLowerCase(Locale.US)
                .replaceAll("[^\\p{IsAlphabetic}\\p{IsDigit}\\s]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (s.isEmpty()) return "";
        String[] tokens = s.split(" ");
        StringBuilder sb = new StringBuilder();
        for (String tok : tokens) {
            if (tok.equals("jl") || tok.equals("jln") || tok.equals("jalan")
                    || tok.equals("gg") || tok.equals("gang")
                    || tok.equals("st") || tok.equals("street")
                    || tok.equals("rd") || tok.equals("road")
                    || tok.equals("ave") || tok.equals("avenue")
                    || tok.equals("ln") || tok.equals("lane")
                    || tok.equals("blvd")) {
                continue;
            }
            if (tok.equals("jend")) tok = "jenderal";
            if (sb.length() > 0) sb.append(' ');
            sb.append(tok);
        }
        return sb.toString().trim();
    }

    public static boolean roadNamesMatch(@Nullable String rawOrNormA, @Nullable String rawOrNormB) {
        String a = normalizeRoadName(rawOrNormA);
        String b = normalizeRoadName(rawOrNormB);
        if (a.length() < 3 || b.length() < 3) return false;
        if (a.equals(b)) return true;
        if (a.length() >= 5 && b.contains(a)) return true;
        if (b.length() >= 5 && a.contains(b)) return true;
        return false;
    }

    public static String formatCompactHudHeadline(NavState state) {
        if (state == null || !state.active) return "NAVIGASI AKTIF";
        String label = actionLabelId(state.action);
        if (!state.distanceText.isEmpty()) {
            return state.distanceText + " -> " + label;
        }
        return label;
    }
}
