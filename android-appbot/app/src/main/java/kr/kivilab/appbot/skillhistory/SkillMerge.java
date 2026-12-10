package kr.kivilab.appbot.skillhistory;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

/** Field-level three-way merge. Structured field values are opaque canonical JSON strings. */
public final class SkillMerge {
    private SkillMerge() {}

    public static final class Conflict {
        public final String base;
        public final String local;
        public final String incoming;

        private Conflict(String base, String local, String incoming) {
            this.base = base;
            this.local = local;
            this.incoming = incoming;
        }
    }

    public static final class Result {
        public final SortedMap<String, String> fields;
        public final SortedMap<String, Conflict> conflicts;

        private Result(SortedMap<String, String> fields, SortedMap<String, Conflict> conflicts) {
            this.fields = Collections.unmodifiableSortedMap(fields);
            this.conflicts = Collections.unmodifiableSortedMap(conflicts);
        }
    }

    public static Result merge(Map<String, String> base, Map<String, String> local,
                               Map<String, String> incoming) {
        TreeSet<String> keys = new TreeSet<>();
        keys.addAll(base.keySet());
        keys.addAll(local.keySet());
        keys.addAll(incoming.keySet());
        SortedMap<String, String> values = new TreeMap<>();
        SortedMap<String, Conflict> conflicts = new TreeMap<>();
        for (String key : keys) {
            String ancestor = base.get(key);
            String here = local.get(key);
            String there = incoming.get(key);
            String chosen = here;
            if (Objects.equals(here, ancestor)) {
                chosen = there;
            } else if (!Objects.equals(here, there) && !Objects.equals(there, ancestor)) {
                conflicts.put(key, new Conflict(ancestor, here, there));
            }
            if (chosen != null) values.put(key, chosen); // Java null is absence, JSON "null" is data.
        }
        return new Result(values, conflicts);
    }
}
