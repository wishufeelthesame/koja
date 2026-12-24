package koja.ui;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import koja.core.Project.Row;
import koja.core.StageStore.RowsResult;
import koja.core.StageStore.Unit;
import koja.core.StageStore.UnitRow;

/**
 * 검수 행이 rows.json의 어느 절에서 왔는지 행 ID로 찾는다(D-105). project.json 행은 구간 ID만 갖고 있어 구간을 여럿이 나눠 쓰면 구별할 수 없다.
 * ID는 원래 행 `r<N>`, 절 하나 `ru<절>`, 되살린 구간 `rs<구간>`이고 병합하면 두 ID를 `+`로 잇는다. 구간 경계에서 나누면 양쪽에 자기 절만 남기고,
 * 한 구간 안에서 나누면 어느 절인지 알 수 없어 모든 출처 뒤에 `_<번호>`를 붙인다.
 */
final class RowOrigins {
    static final String RESTORED_UNIT_PREFIX = "ru";
    static final String RESTORED_SEGMENT_PREFIX = "rs";
    private static final Pattern RESTORED = Pattern.compile("(ru|rs)(\\d{1,9})");
    private static final Pattern SPLIT_SUFFIX = Pattern.compile("(_\\d+)+$");

    /**
     * 행의 절(id 순). units는 들어 있을 수 있는 절이라 실제보다 넓을 수 있다. 한 구간 안에서 나눈 행은 나누기 전의 절이고, 출처를 모르는 행
     * (known이 거짓, 예전 버전의 `+m`)은 그 구간에서 무시되지 않은 절까지 넣는다. whole은 그중 통째로 들어 있는 절이다.
     */
    record Origin(List<Unit> units, List<Unit> whole, boolean known) {
        /** 이 행의 절을 정확히 알 때만 돌려준다. 아니면 빈 목록이다. */
        List<Unit> exactUnits() {
            return known && whole.size() == units.size() ? units : List.of();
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
        Set<Integer> ids = new TreeSet<>();
        Set<Integer> whole = new TreeSet<>();
        boolean known = row.id() != null;
        for (String part : known ? row.id().split("\\+") : new String[0]) {
            String base = SPLIT_SUFFIX.matcher(part).replaceFirst("");
            List<Integer> found = baseUnitIds(base);
            known &= !found.isEmpty();
            ids.addAll(found);
            if (base.equals(part)) {
                whole.addAll(found);
            }
        }
        Set<Integer> rowSegs = Set.copyOf(row.segIds());
        Set<Integer> foundSegs = ids.stream().map(id -> units.get(id).segId()).collect(Collectors.toSet());
        // 구간이 어긋나면 출처 일부가 ID에서 빠진 행이다. 예전 버전에서 나눈 행은 구간 경계에서 나눴어도 나누기 전 ID를 갖고 있다.
        known &= whole.size() == ids.size() ? foundSegs.equals(rowSegs) : foundSegs.containsAll(rowSegs);
        if (!known) {
            for (Integer segId : rowSegs) {
                List<Integer> inSeg = unitIdsBySeg.getOrDefault(segId, List.of());
                List<Integer> kept = inSeg.stream().filter(id -> !ignoredUnitIds.contains(id)).toList();
                ids.addAll(kept.isEmpty() ? inSeg : kept);
            }
        }
        return new Origin(unitsIn(ids, rowSegs), known ? unitsIn(whole, rowSegs) : List.of(), known);
    }

    private List<Unit> unitsIn(Set<Integer> unitIds, Set<Integer> segIds) {
        return unitIds.stream().map(units::get).filter(u -> segIds.contains(u.segId())).toList();
    }

    /** 구간 경계에서 나눈 한쪽의 ID. 한쪽에만 있는 출처는 그대로 두고, 걸친 출처는 이쪽 절만 남긴다. 출처를 모르면 null. */
    String idWithin(Row row, Collection<Integer> segIds) {
        if (!of(row).known()) {
            return null;
        }
        List<String> kept = new ArrayList<>();
        for (String part : row.id().split("\\+")) {
            String base = SPLIT_SUFFIX.matcher(part).replaceFirst("");
            List<Integer> all = baseUnitIds(base);
            List<Integer> inside = all.stream().filter(id -> segIds.contains(units.get(id).segId())).toList();
            if (inside.size() == all.size()) {
                kept.add(part);
            } else {
                inside.forEach(id -> kept.add(RESTORED_UNIT_PREFIX + id + part.substring(base.length())));
            }
        }
        return String.join("+", kept);
    }

    /** 한 구간 안에서 나눈 n번째 행의 ID. */
    static String splitId(String rowId, int n) {
        return String.valueOf(rowId).replace("+", "_" + n + "+") + "_" + n;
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
