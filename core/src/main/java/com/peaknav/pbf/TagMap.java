package com.peaknav.pbf;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * A read-only {@link Map} view of an object's tags, over the list the map data already holds.
 *
 * <p>Every place on the map copied its tags into a HashMap of its own, beside the list of the
 * same tags kept by the parsed tile: about 200 bytes of table and entries per place, 19 MB for
 * the 95,000 places loaded in a plain with mountains in view (#164). The strings were shared;
 * only the structure was paid for twice. A place has a handful of tags, so a search through
 * the list is as quick as a hash lookup.
 *
 * <p>As the HashMap it replaces, a key given twice counts with its last value.
 */
public final class TagMap extends AbstractMap<String, String> {

    private final List<Tag> tags;

    public TagMap(List<Tag> tags) {
        this.tags = tags;
    }

    @Override
    public String get(Object key) {
        int i = lastIndexOf(key, tags.size());
        return i < 0 ? null : tags.get(i).value;
    }

    @Override
    public boolean containsKey(Object key) {
        return lastIndexOf(key, tags.size()) >= 0;
    }

    @Override
    public boolean isEmpty() {
        return tags.isEmpty();
    }

    /** The index of the last tag before {@code end} with this key, or -1. */
    private int lastIndexOf(Object key, int end) {
        if (key == null) {
            return -1;
        }
        for (int i = end - 1; i >= 0; i--) {
            if (key.equals(tags.get(i).key)) {
                return i;
            }
        }
        return -1;
    }

    /** Whether a later tag has the same key, so that this one is overridden. */
    private boolean overridden(int i) {
        String key = tags.get(i).key;
        for (int j = i + 1; j < tags.size(); j++) {
            if (key.equals(tags.get(j).key)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Set<Entry<String, String>> entrySet() {
        return new AbstractSet<Entry<String, String>>() {
            @Override
            public Iterator<Entry<String, String>> iterator() {
                return new Iterator<Entry<String, String>>() {
                    private int next = advance(0);

                    private int advance(int from) {
                        int i = from;
                        while (i < tags.size() && (tags.get(i).key == null || overridden(i))) {
                            i++;
                        }
                        return i;
                    }

                    @Override
                    public boolean hasNext() {
                        return next < tags.size();
                    }

                    @Override
                    public Entry<String, String> next() {
                        if (!hasNext()) {
                            throw new NoSuchElementException();
                        }
                        Tag tag = tags.get(next);
                        next = advance(next + 1);
                        return new SimpleImmutableEntry<>(tag.key, tag.value);
                    }
                };
            }

            @Override
            public int size() {
                int n = 0;
                for (int i = 0; i < tags.size(); i++) {
                    if (tags.get(i).key != null && !overridden(i)) {
                        n++;
                    }
                }
                return n;
            }
        };
    }
}
