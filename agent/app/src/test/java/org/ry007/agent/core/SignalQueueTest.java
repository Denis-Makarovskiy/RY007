package org.ry007.agent.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SignalQueueTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private SignalQueue open() throws Exception {
        return new SignalQueue(new TextFile(new File(tmp.getRoot(), "queue.json")));
    }

    private static JSONObject usage(int i) {
        return SignalEvents.appUsage(1_700_000_000_000L + i * 1000L, "com.example.app" + i, "App " + i, 60);
    }

    @Test
    public void batchIsCappedAt100AndBodyMatchesServerSchema() throws Exception {
        SignalQueue q = open();
        for (int i = 0; i < 150; i++) q.enqueue(usage(i));
        SignalQueue.Batch b = q.nextBatch(0);
        assertEquals(100, b.size());
        JSONObject body = new JSONObject(b.body());
        assertEquals(100, body.getJSONArray("events").length());
        JSONObject first = body.getJSONArray("events").getJSONObject(0);
        assertEquals("app_usage", first.getString("type"));
        assertEquals("2023-11-14T22:13:20Z", first.getString("occurred_at"));
        q.ack(b);
        assertEquals(50, q.size());
        assertEquals(50, q.nextBatch(0).size());
    }

    @Test
    public void retryAfterFailureSendsIdenticalBatchWithSameKeyEvenIfNewEventsArrived() throws Exception {
        SignalQueue q = open();
        for (int i = 0; i < 3; i++) q.enqueue(usage(i));
        SignalQueue.Batch b1 = q.nextBatch(1000);
        q.fail(1000, 0);
        assertNull(q.nextBatch(1000 + 1000));                       // рано: задержка 30 с
        q.enqueue(usage(99));                                        // новое событие не должно менять замороженную пачку
        SignalQueue.Batch b2 = q.nextBatch(1000 + RetryPolicy.delayMs(1, 0));
        assertNotNull(b2);
        assertEquals(b1.key, b2.key);
        assertEquals(b1.body(), b2.body());
        q.ack(b2);
        SignalQueue.Batch b3 = q.nextBatch(0);
        assertEquals(1, b3.size());
        assertNotEquals(b1.key, b3.key);
    }

    @Test
    public void queueAndFrozenBatchSurviveProcessRestart() throws Exception {
        SignalQueue q = open();
        q.enqueue(usage(1));
        q.enqueue(SignalEvents.tamper(1_700_000_000_000L, "signature_invalid", "x"));
        SignalQueue.Batch b = q.nextBatch(0);
        q.fail(5000, 0);
        SignalQueue again = open();
        assertEquals(2, again.size());
        assertEquals(1, again.attempts());
        SignalQueue.Batch b2 = again.nextBatch(5000 + RetryPolicy.delayMs(1, 0));
        assertEquals(b.key, b2.key);
        assertEquals(b.body(), b2.body());
    }

    @Test
    public void overflowDropsOldestOrdinaryButKeepsTamper() throws Exception {
        SignalQueue q = open();
        q.enqueue(SignalEvents.tamper(1_700_000_000_000L, "admin_removal", ""));
        for (int i = 0; i < SignalQueue.MAX_EVENTS + 10; i++) q.enqueue(usage(i % 500));
        assertEquals(SignalQueue.MAX_EVENTS, q.size());
        assertTrue(q.dropped() >= 11);
        boolean tamperKept = false;
        SignalQueue.Batch b = q.nextBatch(0);
        for (int i = 0; i < b.size(); i++) tamperKept |= new JSONObject(b.body()).getJSONArray("events").getJSONObject(i).getString("type").equals("tamper_attempt");
        assertTrue(tamperKept);
    }

    @Test
    public void permanentRejectionDiscardsBatchSoQueueDoesNotStall() throws Exception {
        SignalQueue q = open();
        q.enqueue(usage(1));
        q.enqueue(usage(2));
        SignalQueue.Batch b = q.nextBatch(0);
        assertTrue(SignalQueue.isPermanentRejection(422));
        assertFalse(SignalQueue.isPermanentRejection(429));
        assertFalse(SignalQueue.isPermanentRejection(401));
        assertFalse(SignalQueue.isPermanentRejection(500));
        q.discard(b);
        assertEquals(0, q.size());
        assertEquals(2, q.dropped());
        assertEquals(1, q.droppedBatches());
        assertNull(q.nextBatch(0));
    }

    @Test
    public void backoffGrowsAndIsCapped() {
        long prev = 0;
        for (int a = 1; a <= 8; a++) {
            long d = RetryPolicy.delayMs(a, 0);
            assertTrue(d >= prev);
            prev = d;
        }
        assertEquals(RetryPolicy.MAX_MS, RetryPolicy.delayMs(50, 0));
        assertEquals(30_000, RetryPolicy.delayMs(1, 0));
    }

    @Test
    public void corruptedFileStartsEmptyInsteadOfCrashing() throws Exception {
        new TextFile(new File(tmp.getRoot(), "queue.json")).write("{{{ not json");
        assertEquals(0, open().size());
    }

    @Test
    public void clockJumpBackDoesNotBlockSendingForever() throws Exception {
        SignalQueue q = open();
        q.enqueue(usage(1));
        for (int i = 0; i < 12; i++) q.fail(10_000_000_000L, 0);   // «будущая» отметка (часы потом ушли назад)
        assertNotNull(q.nextBatch(0));
    }

    @Test
    public void everyEventGetsUuid4AndResendCarriesTheSameIds() throws Exception {
        SignalQueue q = open();
        q.enqueue(usage(1));
        q.enqueue(usage(2));
        SignalQueue.Batch b1 = q.nextBatch(1000);
        org.json.JSONArray ev = new JSONObject(b1.body()).getJSONArray("events");
        String id0 = ev.getJSONObject(0).getString("event_id"), id1 = ev.getJSONObject(1).getString("event_id");
        assertTrue(id0.matches("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$"));
        assertNotEquals(id0, id1);
        q.fail(1000, 0);
        // повтор после сбоя и даже после перезапуска процесса (очередь с диска) несёт те же id
        SignalQueue reopened = open();
        SignalQueue.Batch b2 = reopened.nextBatch(1000 + RetryPolicy.delayMs(1, 0));
        org.json.JSONArray ev2 = new JSONObject(b2.body()).getJSONArray("events");
        assertEquals(id0, ev2.getJSONObject(0).getString("event_id"));
        assertEquals(id1, ev2.getJSONObject(1).getString("event_id"));
    }

    @Test
    public void existingEventIdIsKept() throws Exception {
        SignalQueue q = open();
        JSONObject e = usage(1).put("event_id", "11111111-1111-4111-8111-111111111111");
        q.enqueue(e);
        assertEquals("11111111-1111-4111-8111-111111111111",
                new JSONObject(q.nextBatch(0).body()).getJSONArray("events").getJSONObject(0).getString("event_id"));
    }
}
