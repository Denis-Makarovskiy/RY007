package org.ry007.agent.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Очередь сигналов на диске. Отправка пачками до 100 событий; пачка замораживается вместе с ключом идемпотентности и
 * при повторе уходит ровно такой же (сервер по Idempotency-Key вернёт тот же ответ, дублей сигналов не будет).
 * Переполнение: самые старые обычные события отбрасываются (и считаются), tamper_attempt, red_flag и appeal не отбрасываются,
 * пока есть что отбросить кроме них. Сбой отправки: повтор с растущей задержкой; отказ сервера 4xx (кроме 408/429/401/403)
 * значит «пачка никогда не примется»: она отбрасывается и считается, иначе очередь встала бы навсегда.
 */
public final class SignalQueue {
    public static final int MAX_BATCH = 100;
    public static final int MAX_EVENTS = 2000;

    /** Замороженная пачка. {@link #body()} — тело запроса, {@link #key} — Idempotency-Key. */
    public static final class Batch {
        public final String key;
        final List<Long> ids;
        final List<JSONObject> events;

        Batch(String key, List<Long> ids, List<JSONObject> events) {
            this.key = key;
            this.ids = ids;
            this.events = events;
        }

        public int size() { return events.size(); }

        public String body() {
            JSONArray arr = new JSONArray();
            for (JSONObject e : events) arr.put(e);
            try {
                return new JSONObject().put("events", arr).toString();
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final Set<String> KEEP = new HashSet<>(java.util.Arrays.asList("tamper_attempt", "red_flag", "appeal"));

    private final TextFile file;
    private final List<Long> ids = new ArrayList<>();
    private final List<JSONObject> events = new ArrayList<>();
    private long nextId = 1;
    private String inflightKey;
    private List<Long> inflightIds = new ArrayList<>();
    private int attempts;
    private long nextAttemptAtMs;
    private long dropped;
    private long droppedBatches;

    public SignalQueue(TextFile file) {
        this.file = file;
        load();
    }

    private void load() {
        String text = file.read();
        if (text == null) return;
        try {
            JSONObject o = new JSONObject(text);
            nextId = o.optLong("next", 1);
            attempts = o.optInt("attempts", 0);
            nextAttemptAtMs = o.optLong("next_attempt_at", 0);
            dropped = o.optLong("dropped", 0);
            droppedBatches = o.optLong("dropped_batches", 0);
            JSONArray arr = o.getJSONArray("events");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.getJSONObject(i);
                ids.add(item.getLong("q"));
                events.add(item.getJSONObject("e"));
            }
            if (!o.isNull("inflight_key")) {
                inflightKey = o.getString("inflight_key");
                JSONArray in = o.getJSONArray("inflight_ids");
                for (int i = 0; i < in.length(); i++) inflightIds.add(in.getLong(i));
            }
        } catch (JSONException e) {
            ids.clear();   // повреждённая очередь не должна ронять агента: начинаем с пустой
            events.clear();
            inflightKey = null;
            inflightIds = new ArrayList<>();
        }
    }

    private void save() {
        try {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < events.size(); i++) arr.put(new JSONObject().put("q", ids.get(i)).put("e", events.get(i)));
            JSONObject o = new JSONObject().put("next", nextId).put("attempts", attempts).put("next_attempt_at", nextAttemptAtMs)
                    .put("dropped", dropped).put("dropped_batches", droppedBatches).put("events", arr);
            if (inflightKey != null) o.put("inflight_key", inflightKey).put("inflight_ids", new JSONArray(inflightIds));
            file.write(o.toString());
        } catch (JSONException | IOException e) {
            throw new IllegalStateException("signal queue write failed", e);
        }
    }

    /**
     * Ставит событие в очередь и сразу пишет очередь на диск. Событию без {@code event_id} выдаётся UUID v4 (ADR-017): он остаётся
     * в записи, так что повторная отправка той же записи (та же пачка, сбой сети) несёт тот же id и сервер её отсекает.
     */
    public synchronized void enqueue(JSONObject event) {
        if (!event.has("event_id")) {
            try {
                event.put("event_id", UUID.randomUUID().toString());
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
        ids.add(nextId++);
        events.add(event);
        trim();
        save();
    }

    private void trim() {
        while (events.size() > MAX_EVENTS) {
            int victim = -1;
            for (int i = 0; i < events.size(); i++) {
                if (inflightIds.contains(ids.get(i))) continue;
                if (!KEEP.contains(events.get(i).optString("type"))) { victim = i; break; }
            }
            if (victim < 0) {   // остались только важные: отбрасываем самое старое из них, не из замороженной пачки
                for (int i = 0; i < events.size(); i++) if (!inflightIds.contains(ids.get(i))) { victim = i; break; }
            }
            if (victim < 0) return;
            ids.remove(victim);
            events.remove(victim);
            dropped++;
        }
    }

    public synchronized int size() { return events.size(); }
    public synchronized long dropped() { return dropped; }
    public synchronized long droppedBatches() { return droppedBatches; }
    public synchronized int attempts() { return attempts; }
    public synchronized long nextAttemptAtMs() { return nextAttemptAtMs; }

    /** @return пачка к отправке или null, если очередь пуста или ещё не время повтора */
    public synchronized Batch nextBatch(long nowMs) {
        if (events.isEmpty()) return null;
        if (nextAttemptAtMs - nowMs > RetryPolicy.MAX_MS * 1.3) nextAttemptAtMs = 0;   // часы ушли назад: не ждём дольше максимума
        if (nowMs < nextAttemptAtMs) return null;
        if (inflightKey == null) {
            inflightKey = UUID.randomUUID().toString();
            inflightIds = new ArrayList<>(ids.subList(0, Math.min(MAX_BATCH, ids.size())));
            save();
        }
        List<Long> bIds = new ArrayList<>();
        List<JSONObject> bEvents = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            if (inflightIds.contains(ids.get(i))) {
                bIds.add(ids.get(i));
                bEvents.add(events.get(i));
            }
        }
        if (bEvents.isEmpty()) {   // замороженные события пропали (не должно случаться): снять заморозку
            inflightKey = null;
            inflightIds = new ArrayList<>();
            save();
            return null;
        }
        return new Batch(inflightKey, bIds, bEvents);
    }

    public synchronized void ack(Batch b) {
        for (int i = events.size() - 1; i >= 0; i--) {
            if (b.ids.contains(ids.get(i))) {
                ids.remove(i);
                events.remove(i);
            }
        }
        inflightKey = null;
        inflightIds = new ArrayList<>();
        attempts = 0;
        nextAttemptAtMs = 0;
        save();
    }

    /** Сбой отправки: повторим позже. {@code jitter} 0..1. */
    public synchronized void fail(long nowMs, double jitter) {
        attempts++;
        nextAttemptAtMs = nowMs + RetryPolicy.delayMs(attempts, jitter);
        save();
    }

    /** Сервер отказал насовсем (например 422): пачка отбрасывается, её события считаются потерянными. */
    public synchronized void discard(Batch b) {
        dropped += b.size();
        droppedBatches++;
        ack(b);
    }

    /** Отказ HTTP, после которого пачку повторять бессмысленно. */
    public static boolean isPermanentRejection(int httpCode) {
        return httpCode >= 400 && httpCode < 500 && httpCode != 401 && httpCode != 403 && httpCode != 408 && httpCode != 409
                && httpCode != 429;
    }
}
