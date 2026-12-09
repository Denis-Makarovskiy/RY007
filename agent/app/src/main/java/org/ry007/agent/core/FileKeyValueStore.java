package org.ry007.agent.core;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** KeyValueStore на одном JSON-файле с атомарной записью. Подходит для десятка ключей состояния. */
public final class FileKeyValueStore implements KeyValueStore {
    private final TextFile file;
    private final Map<String, String> data = new LinkedHashMap<>();

    public FileKeyValueStore(File f) {
        this.file = new TextFile(f);
        String text = file.read();
        if (text != null) {
            try {
                JSONObject o = new JSONObject(text);
                for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                    String k = it.next();
                    data.put(k, o.getString(k));
                }
            } catch (JSONException e) {
                data.clear();   // повреждённый файл = пустое состояние (безопаснее, чем падать на старте)
            }
        }
    }

    @Override
    public synchronized String get(String key) {
        return data.get(key);
    }

    @Override
    public synchronized void put(String key, String value) {
        data.put(key, value);
        flush();
    }

    @Override
    public synchronized void remove(String key) {
        if (data.remove(key) != null) flush();
    }

    private void flush() {
        try {
            file.write(new JSONObject(data).toString());
        } catch (IOException e) {
            throw new IllegalStateException("kv write failed", e);
        }
    }
}
