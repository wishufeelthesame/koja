package koja.ui;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import koja.core.Project.Row;
import koja.core.StageStore.RowsResult;
import koja.core.StageStore.Unit;
import koja.core.StageStore.UnitRow;

/**
 * 검수 행이 rows.json의 어느 절에서 왔는지 행 ID로 찾는다(D-105). project.json 행은 구간 ID만 갖고 있어 구간을 여럿이 나눠 쓰면 구별할 수 없다.
 * ID는 원래 행 `r<N>`, 절 하나 `ru<절>`, 되살린 구간 `rs<구간>`이고 병합하면 두 ID를 `.`으로 잇는다. 출처 뒤의 `_<번호>`는 그 일부가 들어 있다는 뜻,
 * `~<번호>`는 들어 있을 수도 있다는 뜻이고 번호 값에는 뜻이 없다. `+`가 든 ID는 예전 버전이 병합한 행이라 출처가 빠져 있을 수 있다.
 */
final class RowOrigins {
    static final String RESTORED_UNIT_PREFIX = "ru";
    static final String RESTORED_SEGMENT_PREFIX = "rs";
    private static final Pattern RESTORED = Pattern.compile("(ru|rs)(\\d{1,9})");
    private static final Pattern MAYBE_PARTIAL = Pattern.compile("[_~]\\d|\\+");
    private static final Pattern PART = Pattern.compile("(.*?)((?:[_~]\\d+)*)", Pattern.DOTALL);

    /**
     * 행의 절(id 순). units는 들어 있을 수 있는 절이라 실제보다 넓을 수 있고, exact면 units가 통째로 들어 있다. known이 거짓이면 ID로 출처를 찾지 못해
     * 그 구간에서 무시되지 않은 절까지 넣은 것이다. 실제로 든 절 가운데 가장 뒤의 id는 latest 이상, 가장 앞의 id는 earliest 이하다.
     */
    record Origin(List<Unit> units, boolean known, boolean exact, int latest, int earliest) {
        /** 이 행의 절을 정확히 알 때만 돌려준다. 아니면 빈 목록이다. */
        List<Unit> exactUnits() {
            return exact ? units : List.of();
        }
    }

    /** ID를 `.`으로 나눈 출처 하나. unitIds가 비었으면 rows.json에서 찾지 못한 것이다. */
    private record Part(String base, String suffix, List<Integer> unitIds) {
        String id() {
            return base + suffix;
        }
    }

    private final Map<Integer, Unit> units = new TreeMap<>();
    private final Map<Integer, List<Integer>> unitIdsBySeg = new HashMap<>();
    private final Map<String, List<Integer>> unitIdsByRow = new HashMap<>();
    private final Set<Integer> ignoredUnitIds = new HashSet<>();

    /** rowsResult가 null이면 모든 행의 절이 비어 있다. */
    RowOrigins(RowsResult rowsResult) {
        if (rowsResult == null) {
            return;
        }
        for (Unit u : rowsResult.units()) {
            units.put(u.id(), u);
        }
        unitIdsBySeg.putAll(units.values().stream().collect(
                Collectors.groupingBy(Unit::segId, Collectors.mapping(Unit::id, Collectors.toList()))));
        for (UnitRow r : rowsResult.rows()) {
            unitIdsByRow.put(r.id(), r.unitIds());
        }
        ignoredUnitIds.addAll(rowsResult.ignoredUnitIds());
    }

    Unit unit(int unitId) {
        return units.get(unitId);
    }

    Collection<Unit> units() {
        return units.values();
    }

    Origin of(Row row) {
        Set<Integer> rowSegs = Set.copyOf(row.segIds());
        Set<Integer> foundSegs = new HashSet<>();
        Set<Integer> ids = new TreeSet<>();
        boolean known = true;
        boolean exact = true;
        int latest = Integer.MIN_VALUE;
        int earliest = Integer.MAX_VALUE;
        for (Part part : parts(row)) {
            known &= !part.unitIds().isEmpty();
            exact &= part.suffix().isEmpty();
            part.unitIds().forEach(id -> foundSegs.add(units.get(id).segId()));
            List<Integer> inside = part.unitIds().stream().filter(id -> rowSegs.contains(units.get(id).segId())).toList();
            ids.addAll(inside);
            if (!inside.isEmpty() && !part.suffix().contains("~")) {
                boolean whole = part.suffix().isEmpty();
                latest = Math.max(latest, whole ? inside.getLast() : inside.getFirst());
                earliest = Math.min(earliest, whole ? inside.getFirst() : inside.getLast());
            }
        }
        // 구간이 어긋나면 출처 일부가 ID에서 빠진 행이다. 예전 버전에서 나눈 행은 구간 경계에서 나눴어도 나누기 전 ID를 갖고 있다.
        known &= exact ? foundSegs.equals(rowSegs) : foundSegs.containsAll(rowSegs);
        if (!known) {
            ids.addAll(notIgnoredIn(rowSegs));
        }
        if (!ids.isEmpty()) {
            latest = Math.max(latest, Collections.min(ids));
            earliest = Math.min(earliest, Collections.max(ids));
        }
        return new Origin(ids.stream().map(units::get).toList(), known, known && exact, latest, earliest);
    }

    /**
     * 구간의 일부만 들어 있을 수 있는 행인지. 그런 행은 rows.json이 없으면 구간의 어디까지가 자기 것인지 알 수 없다.
     * 예전 버전이 병합한 ID(`+`)는 뒤 행의 번호를 남기지 않아, 나눈 행이 들었는지 알 수 없다.
     */
    static boolean maybePartial(Row row) {
        return MAYBE_PARTIAL.matcher(String.valueOf(row.id())).find();
    }

    private List<Part> parts(Row row) {
        String id = String.valueOf(row.id());
        if (id.contains("+") && !units.isEmpty()) {
            // 예전 버전은 병합한 뒤 행을 빠뜨리거나 `+m`으로만 남겼고, 나눌 때도 전체 뒤에만 번호를 붙였다. 있을 수 있는 절을 모두 적는다.
            Set<Integer> ids = new TreeSet<>(notIgnoredIn(row.segIds()));
            for (String old : id.split("[+.]")) {
                part(old).unitIds().stream().filter(u -> row.segIds().contains(units.get(u).segId())).forEach(ids::add);
            }
            if (!ids.isEmpty()) {
                return ids.stream().map(u -> new Part(RESTORED_UNIT_PREFIX + u, "~0", List.of(u))).toList();
            }
        }
        List<Part> parts = new ArrayList<>();
        for (String text : id.split("\\.")) {
            Part part = part(text);
            List<Integer> inside = part.unitIds().stream().filter(u -> row.segIds().contains(units.get(u).segId())).toList();
            if (part.suffix().isEmpty() || inside.isEmpty() || inside.size() == part.unitIds().size()) {
                parts.add(part);
                continue;
            }
            // 예전 버전이 구간 경계에서 나눈 행이다. 다른 쪽 구간의 절을 남겨 두면 그 구간의 행과 병합했을 때 없는 절이 든 것으로 보인다.
            String suffix = inside.size() == 1 ? part.suffix() : part.suffix().replace('_', '~');
            inside.forEach(u -> parts.add(new Part(RESTORED_UNIT_PREFIX + u, suffix, List.of(u))));
        }
        return compact(parts.stream());
    }

    /** 같은 출처를 하나로 합치고 번호를 1로 줄인다. 그대로 두면 나눴다 병합할 때마다 ID가 두 배로 길어진다(D-114). */
    private static List<Part> compact(Stream<Part> parts) {
        return parts.map(p -> new Part(p.base(), p.suffix().isEmpty() ? "" : p.suffix().contains("~") ? "~1" : "_1", p.unitIds()))
                .distinct().toList();
    }

    private Part part(String text) {
        Matcher m = PART.matcher(text);
        m.matches();
        return new Part(m.group(1), m.group(2), baseUnitIds(m.group(1)));
    }

    /** 구간마다 무시되지 않은 절. 모두 무시된 구간은 통째로 되살린 것이므로 모든 절이다. */
    private Set<Integer> notIgnoredIn(Collection<Integer> segIds) {
        Set<Integer> ids = new HashSet<>();
        for (Integer segId : segIds) {
            List<Integer> inSeg = unitIdsBySeg.getOrDefault(segId, List.of());
            List<Integer> kept = inSeg.stream().filter(id -> !ignoredUnitIds.contains(id)).toList();
            ids.addAll(kept.isEmpty() ? inSeg : kept);
        }
        return ids;
    }

    /** 두 행을 병합한 행의 ID. */
    String mergedId(Row first, Row second) {
        return compact(Stream.of(first, second).flatMap(r -> parts(r).stream())).stream()
                .map(Part::id).collect(Collectors.joining("."));
    }

    /** 구간 경계에서 나눈 한쪽의 ID. 한쪽에만 있는 출처는 그대로 두고, 걸친 출처는 이쪽 절만 남긴다. 출처를 모르면 null. */
    String idWithin(Row row, Collection<Integer> segIds) {
        if (!of(row).known()) {
            return null;
        }
        List<String> kept = new ArrayList<>();
        for (Part part : parts(row)) {
            List<Integer> inside = part.unitIds().stream().filter(id -> segIds.contains(units.get(id).segId())).toList();
            if (inside.size() == part.unitIds().size()) {
                kept.add(part.id());
            } else {
                inside.forEach(id -> kept.add(RESTORED_UNIT_PREFIX + id + part.suffix()));
            }
        }
        return String.join(".", kept);
    }

    /** 한 구간 안에서 나눈 앞·뒤 행의 ID. 어느 절이 어느 쪽인지 모를 때 쓴다. 출처가 여럿이면 한쪽에 하나도 없는 출처가 있을 수 있다. */
    List<String> splitIds(Row row) {
        List<Part> parts = parts(row);
        String mark = parts.size() == 1 ? "_" : "~";
        return IntStream.of(1, 2)
                .mapToObj(n -> parts.stream().map(p -> p.id() + mark + n).collect(Collectors.joining("."))).toList();
    }

    /**
     * 한 구간 안에서 나눈 앞·뒤 행의 ID. lengths는 이 행에 실제로 든 절의 글자 수(절 순서), wholeIds는 그중 통째로 든 절,
     * firstLength는 앞 행의 글자 수다. 나눌 자리에 걸친 절만 `_1`·`_2`를 붙인다.
     */
    List<String> splitIds(Row row, SequencedMap<Integer, Integer> lengths, Set<Integer> wholeIds, int firstLength) {
        Set<Integer> before = new HashSet<>();
        Set<Integer> after = new HashSet<>();
        int at = 0;
        for (Map.Entry<Integer, Integer> e : lengths.entrySet()) {
            int end = at + e.getValue();
            if (at < firstLength || end <= firstLength) {
                before.add(e.getKey());
            }
            if (end > firstLength) {
                after.add(e.getKey());
            }
            at = end;
        }
        Set<String> first = new LinkedHashSet<>();
        Set<String> second = new LinkedHashSet<>();
        for (Part part : parts(row)) {
            boolean whole = wholeIds.containsAll(part.unitIds());
            if (whole && Collections.disjoint(after, part.unitIds())) {
                first.add(part.base());
                continue;
            }
            if (whole && Collections.disjoint(before, part.unitIds())) {
                second.add(part.base());
                continue;
            }
            for (Integer id : part.unitIds()) {
                String name = (part.unitIds().size() == 1 ? part.base() : RESTORED_UNIT_PREFIX + id)
                        + (wholeIds.contains(id) ? "" : part.suffix().replace('~', '_'));
                boolean both = before.contains(id) && after.contains(id);
                if (before.contains(id)) {
                    first.add(both ? name + "_1" : name);
                }
                if (after.contains(id)) {
                    second.add(both ? name + "_2" : name);
                }
            }
        }
        return first.isEmpty() || second.isEmpty() ? splitIds(row)
                : List.of(String.join(".", first), String.join(".", second));
    }

    /** 이 행들에 들어 있거나 들어 있을 수 있는 절 ID. */
    Set<Integer> unitIdsIn(Collection<Row> rows) {
        return rows.stream().flatMap(r -> of(r).units().stream()).map(Unit::id).collect(Collectors.toSet());
    }

    private List<Integer> baseUnitIds(String base) {
        List<Integer> own = unitIdsByRow.get(base);
        if (own != null) {
            return own;
        }
        Matcher m = RESTORED.matcher(base);
        if (!m.matches()) {
            return List.of();
        }
        int n = Integer.parseInt(m.group(2));
        if (m.group(1).equals(RESTORED_SEGMENT_PREFIX)) {
            return unitIdsBySeg.getOrDefault(n, List.of());
        }
        return units.containsKey(n) ? List.of(n) : List.of();
    }
}
