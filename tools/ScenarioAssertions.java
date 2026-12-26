import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Generic declarative assertion evaluator for {@link ScenarioRunnerCommand} supporting {@code
 * xray-batch} pixel {@code asserts} and {@code assert-status} {@code rules}. Fails loudly on any
 * unknown assertion key/operator ({@code unknownAssert(...)}), vacuous rule, missing field ({@code
 * missingField(...)}), or malformed/non-finite operand.
 */
final class ScenarioAssertions {

    private static final Set<String> KNOWN_XRAY_ASSERT_KEYS =
            Set.of(
                    "index",
                    "isSky",
                    "clipmapLod",
                    "streamType",
                    "worldY",
                    "skyLight",
                    "luma",
                    "blockContains");
    private static final Set<String> KNOWN_RANGE_OPS = Set.of("eq", "min", "max");
    private static final Set<String> KNOWN_STATUS_RULE_KEYS =
            Set.of("field", "eq", "min", "max", "maxDelta");

    private ScenarioAssertions() {}

    static void evaluateXrayAsserts(
            List<String> xrs, List<Object> rawAsserts, List<String> failures) {
        if (rawAsserts == null || rawAsserts.isEmpty()) {
            failures.add("emptyXrayAsserts");
            return;
        }
        for (int rIdx = 0; rIdx < rawAsserts.size(); rIdx++) {
            Object rawRule = rawAsserts.get(rIdx);
            if (!(rawRule instanceof Map<?, ?> rawMap)) {
                failures.add("invalidXrayAssert(" + rIdx + ")");
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> rule = (Map<String, Object>) rawMap;
            boolean badKey = false;
            int predicateCount = 0;
            for (String key : rule.keySet()) {
                if (!KNOWN_XRAY_ASSERT_KEYS.contains(key)) {
                    failures.add("unknownAssert(" + key + ")");
                    badKey = true;
                } else if (!"index".equals(key)) {
                    predicateCount++;
                }
            }
            if (badKey) {
                continue;
            }
            if (predicateCount == 0) {
                failures.add("emptyXrayAssert(" + rIdx + ")");
                continue;
            }

            int startIdx;
            int endIdx;
            if (rule.containsKey("index")) {
                Integer parsedIdx = toExactIntOrNull(rule.get("index"));
                if (parsedIdx == null) {
                    failures.add("invalidAssert(index)");
                    continue;
                }
                if (parsedIdx < 0 || parsedIdx >= xrs.size()) {
                    failures.add(
                            "xrayAssertIndexOutOfRange(" + parsedIdx + ",size=" + xrs.size() + ")");
                    continue;
                }
                startIdx = parsedIdx;
                endIdx = parsedIdx + 1;
            } else {
                startIdx = 0;
                endIdx = xrs.size();
            }

            for (int pxIdx = startIdx; pxIdx < endIdx; pxIdx++) {
                String xr = xrs.get(pxIdx);
                evaluateSinglePixelRule(pxIdx, xr == null ? "" : xr, rule, failures);
            }
        }
    }

    private static void evaluateSinglePixelRule(
            int pxIdx, String xr, Map<String, Object> rule, List<String> failures) {
        String prefix = "px[" + pxIdx + "].";
        Map<String, Object> root = parseObjectOrEmpty(xr);
        Map<String, Object> gpu = subMap(root, "gpu");
        Map<String, Object> lodProbe = subMap(gpu, "lodProbe");
        Map<String, Object> cpuRaycast = subMap(root, "cpuRaycast");

        if (rule.containsKey("isSky")) {
            Boolean expected = extractBoolSpec(rule.get("isSky"), "isSky", failures);
            if (expected != null) {
                Object rawSky = firstPresent(gpu, root, "isSky");
                if (!(rawSky instanceof Boolean actual)) {
                    failures.add("missingField(" + prefix + "isSky)");
                } else if (actual.booleanValue() != expected.booleanValue()) {
                    failures.add(prefix + "isSky=" + actual + "!=" + expected);
                }
            }
        }
        if (rule.containsKey("clipmapLod")) {
            Object rawLod = firstPresent(lodProbe, gpu, root, "clipmapLod");
            checkNumericSpec(
                    prefix + "clipmapLod",
                    toFiniteDoubleOrNaN(rawLod),
                    rule.get("clipmapLod"),
                    failures);
        }
        if (rule.containsKey("streamType")) {
            Object rawStream = firstPresent(gpu, root, "streamType");
            checkNumericSpec(
                    prefix + "streamType",
                    toFiniteDoubleOrNaN(rawStream),
                    rule.get("streamType"),
                    failures);
        }
        if (rule.containsKey("worldY")) {
            Object rawY = firstPresent(gpu, root, "worldY");
            checkNumericSpec(
                    prefix + "worldY", toFiniteDoubleOrNaN(rawY), rule.get("worldY"), failures);
        }
        if (rule.containsKey("skyLight")) {
            Object rawSkyLight = firstPresent(gpu, root, "skyLight");
            checkNumericSpec(
                    prefix + "skyLight",
                    toFiniteDoubleOrNaN(rawSkyLight),
                    rule.get("skyLight"),
                    failures);
        }
        if (rule.containsKey("luma")) {
            double luma = computePixelLuma(gpu, root);
            checkNumericSpec(prefix + "luma", luma, rule.get("luma"), failures);
        }
        if (rule.containsKey("blockContains")) {
            Object needleObj = rule.get("blockContains");
            if (!(needleObj instanceof String needle) || needle.isEmpty()) {
                failures.add("invalidAssert(" + prefix + "blockContains)");
            } else {
                String blockState = firstPresentString(cpuRaycast, root, gpu, "blockState");
                String blockId = firstPresentString(cpuRaycast, root, gpu, "blockId");
                String block = firstPresentString(cpuRaycast, root, gpu, "block");
                if (blockState == null && blockId == null && block == null) {
                    failures.add("missingField(" + prefix + "block)");
                } else {
                    boolean matched =
                            (blockState != null && blockState.contains(needle))
                                    || (blockId != null && blockId.contains(needle))
                                    || (block != null && block.contains(needle));
                    if (!matched) {
                        String got =
                                blockState != null
                                        ? blockState
                                        : (blockId != null ? blockId : block);
                        failures.add(prefix + "blockContains(" + needle + ",got=" + got + ")");
                    }
                }
            }
        }
    }

    static void evaluateStatusRules(
            String curStatusJson,
            String baselineStatusJson,
            List<Object> rawRules,
            List<String> failures) {
        if (rawRules == null || rawRules.isEmpty()) {
            failures.add("emptyStatusRules");
            return;
        }
        Map<String, Object> curMap = parseObjectOrEmpty(curStatusJson);
        Map<String, Object> baseMap = parseObjectOrEmpty(baselineStatusJson);

        for (int i = 0; i < rawRules.size(); i++) {
            Object rawRule = rawRules.get(i);
            if (!(rawRule instanceof Map<?, ?> rawMap)) {
                failures.add("invalidStatusRule(" + i + ")");
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> rule = (Map<String, Object>) rawMap;
            boolean badOp = false;
            int opCount = 0;
            for (String k : rule.keySet()) {
                if (!KNOWN_STATUS_RULE_KEYS.contains(k)) {
                    failures.add("unknownAssert(" + k + ")");
                    badOp = true;
                } else if (!"field".equals(k)) {
                    opCount++;
                }
            }
            if (badOp) {
                continue;
            }
            String field = rule.get("field") instanceof String s ? s.trim() : "";
            if (field.isEmpty()) {
                failures.add("missingAssertField(" + i + ")");
                continue;
            }
            if (opCount == 0) {
                failures.add("emptyStatusRule(" + field + ")");
                continue;
            }
            if (!curMap.containsKey(field) || curMap.get(field) == null) {
                failures.add("missingField(" + field + ")");
                continue;
            }
            Object actual = curMap.get(field);
            if (rule.containsKey("eq")) {
                Object expected = rule.get("eq");
                if (expected == null
                        || (expected instanceof Number n && !Double.isFinite(n.doubleValue()))) {
                    failures.add("invalidAssert(status." + field + ".eq)");
                } else if (!valuesEqual(actual, expected)) {
                    failures.add("status." + field + "=" + actual + "!=" + expected);
                }
            }
            if (rule.containsKey("min")) {
                double minVal = toFiniteDoubleOrNaN(rule.get("min"));
                if (!Double.isFinite(minVal)) {
                    failures.add("invalidAssert(status." + field + ".min)");
                } else {
                    double actualNum = toFiniteDoubleOrNaN(actual);
                    if (!Double.isFinite(actualNum) || actualNum < minVal) {
                        failures.add(
                                String.format(
                                        Locale.ROOT,
                                        "status.%s=%.4f<%.4f",
                                        field,
                                        actualNum,
                                        minVal));
                    }
                }
            }
            if (rule.containsKey("max")) {
                double maxVal = toFiniteDoubleOrNaN(rule.get("max"));
                if (!Double.isFinite(maxVal)) {
                    failures.add("invalidAssert(status." + field + ".max)");
                } else {
                    double actualNum = toFiniteDoubleOrNaN(actual);
                    if (!Double.isFinite(actualNum) || actualNum > maxVal) {
                        failures.add(
                                String.format(
                                        Locale.ROOT,
                                        "status.%s=%.4f>%.4f",
                                        field,
                                        actualNum,
                                        maxVal));
                    }
                }
            }
            if (rule.containsKey("maxDelta")) {
                double maxDelta = toFiniteDoubleOrNaN(rule.get("maxDelta"));
                if (!Double.isFinite(maxDelta)) {
                    failures.add("invalidAssert(status." + field + ".maxDelta)");
                } else {
                    double actualNum = toFiniteDoubleOrNaN(actual);
                    double baseNum =
                            baseMap.containsKey(field)
                                    ? toFiniteDoubleOrNaN(baseMap.get(field))
                                    : Double.NaN;
                    if (!Double.isFinite(actualNum) || !Double.isFinite(baseNum)) {
                        failures.add("missingBaselineField(" + field + ")");
                    } else {
                        double delta = actualNum - baseNum;
                        if (delta > maxDelta + 1e-9) {
                            failures.add(
                                    String.format(
                                            Locale.ROOT,
                                            "status.%s.delta=%.4f>%.4f",
                                            field,
                                            delta,
                                            maxDelta));
                        }
                    }
                }
            }
        }
    }

    private static Boolean extractBoolSpec(Object spec, String fieldName, List<String> failures) {
        if (spec instanceof Boolean b) {
            return b;
        }
        if (spec instanceof Map<?, ?> m) {
            for (Object k : m.keySet()) {
                if (!"eq".equals(k)) {
                    failures.add("unknownAssert(" + fieldName + "." + k + ")");
                    return null;
                }
            }
            Object eq = m.get("eq");
            if (eq instanceof Boolean b) {
                return b;
            }
        }
        failures.add("invalidAssert(" + fieldName + ")");
        return null;
    }

    private static void checkNumericSpec(
            String label, double actual, Object spec, List<String> failures) {
        if (spec instanceof Number n) {
            double eq = n.doubleValue();
            if (!Double.isFinite(eq)) {
                failures.add("invalidAssert(" + label + ")");
                return;
            }
            if (!Double.isFinite(actual)) {
                failures.add("missingField(" + label + ")");
                return;
            }
            if (Math.abs(actual - eq) > 1e-6) {
                failures.add(String.format(Locale.ROOT, "%s=%.4f!=%.4f", label, actual, eq));
            }
            return;
        }
        if (!(spec instanceof Map<?, ?> m)) {
            failures.add("invalidAssert(" + label + ")");
            return;
        }
        if (m.isEmpty()) {
            failures.add("emptyNumericAssert(" + label + ")");
            return;
        }
        for (Object k : m.keySet()) {
            if (!KNOWN_RANGE_OPS.contains(String.valueOf(k))) {
                failures.add("unknownAssert(" + label + "." + k + ")");
                return;
            }
        }
        double eq = Double.NaN;
        double min = Double.NaN;
        double max = Double.NaN;
        if (m.containsKey("eq")) {
            eq = toFiniteDoubleOrNaN(m.get("eq"));
            if (!Double.isFinite(eq)) {
                failures.add("invalidAssert(" + label + ".eq)");
                return;
            }
        }
        if (m.containsKey("min")) {
            min = toFiniteDoubleOrNaN(m.get("min"));
            if (!Double.isFinite(min)) {
                failures.add("invalidAssert(" + label + ".min)");
                return;
            }
        }
        if (m.containsKey("max")) {
            max = toFiniteDoubleOrNaN(m.get("max"));
            if (!Double.isFinite(max)) {
                failures.add("invalidAssert(" + label + ".max)");
                return;
            }
        }
        if (!Double.isFinite(actual)) {
            failures.add("missingField(" + label + ")");
            return;
        }
        if (m.containsKey("eq") && Math.abs(actual - eq) > 1e-6) {
            failures.add(String.format(Locale.ROOT, "%s=%.4f!=%.4f", label, actual, eq));
        }
        if (m.containsKey("min") && actual < min - 1e-9) {
            failures.add(String.format(Locale.ROOT, "%s=%.4f<%.4f", label, actual, min));
        }
        if (m.containsKey("max") && actual > max + 1e-9) {
            failures.add(String.format(Locale.ROOT, "%s=%.4f>%.4f", label, actual, max));
        }
    }

    private static double computePixelLuma(Map<String, Object> gpu, Map<String, Object> root) {
        Map<String, Object> stages = subMap(gpu, "stageColors");
        if (stages.isEmpty()) {
            stages = subMap(root, "stageColors");
        }
        Object rawRgb = stages.get("4_after_translucent");
        if (rawRgb == null) {
            rawRgb = root.get("4_after_translucent");
        }
        if (!(rawRgb instanceof List<?> list) || list.size() < 3) {
            return Double.NaN;
        }
        double r = toFiniteDoubleOrNaN(list.get(0));
        double g = toFiniteDoubleOrNaN(list.get(1));
        double b = toFiniteDoubleOrNaN(list.get(2));
        if (!Double.isFinite(r) || !Double.isFinite(g) || !Double.isFinite(b)) {
            return Double.NaN;
        }
        return ProbeCommand.relativeLuma(new float[] {(float) r, (float) g, (float) b});
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> subMap(Map<String, Object> parent, String key) {
        if (parent == null || parent.isEmpty()) {
            return Map.of();
        }
        Object v = parent.get(key);
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static Object firstPresent(
            Map<String, Object> primary, Map<String, Object> fallback, String key) {
        if (primary != null && primary.containsKey(key) && primary.get(key) != null) {
            return primary.get(key);
        }
        return fallback != null ? fallback.get(key) : null;
    }

    private static Object firstPresent(
            Map<String, Object> m1, Map<String, Object> m2, Map<String, Object> m3, String key) {
        Object v = firstPresent(m1, m2, key);
        return v != null ? v : (m3 != null ? m3.get(key) : null);
    }

    private static String firstPresentString(
            Map<String, Object> m1, Map<String, Object> m2, Map<String, Object> m3, String key) {
        Object v = firstPresent(m1, m2, m3, key);
        return v instanceof String s ? s : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseObjectOrEmpty(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Object parsed = CliSupport.MiniJson.parse(json);
            return parsed instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        } catch (Exception _) {
            return Map.of();
        }
    }

    private static boolean valuesEqual(Object actual, Object expected) {
        if (actual == null || expected == null) {
            return false;
        }
        if (actual instanceof Number a && expected instanceof Number e) {
            double av = a.doubleValue();
            double ev = e.doubleValue();
            return Double.isFinite(av) && Double.isFinite(ev) && Math.abs(av - ev) <= 1e-6;
        }
        return actual.getClass().equals(expected.getClass()) && actual.equals(expected);
    }

    private static double toFiniteDoubleOrNaN(Object v) {
        if (v instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : Double.NaN;
        }
        return Double.NaN;
    }

    private static Integer toExactIntOrNull(Object v) {
        if (!(v instanceof Number n)) {
            return null;
        }
        double d = n.doubleValue();
        if (!Double.isFinite(d)
                || Math.rint(d) != d
                || d < Integer.MIN_VALUE
                || d > Integer.MAX_VALUE) {
            return null;
        }
        return (int) d;
    }
}
