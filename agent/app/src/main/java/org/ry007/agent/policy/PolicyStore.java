package org.ry007.agent.policy;

import org.json.JSONException;
import org.ry007.agent.AgentLog;
import org.ry007.agent.core.PolicyEnvelope;
import org.ry007.agent.core.TextFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * «Последняя рабочая политика»: проверенный по подписи и успешно применённый envelope. Лежит на диске, чтобы меры
 * действовали и снимались по сроку без сети и после перезагрузки. Файл лежит в закрытом каталоге приложения; при чтении
 * он всё равно разбирается как обычные данные (подпись проверена при получении).
 */
public final class PolicyStore {
    private final TextFile file;
    private PolicyEnvelope cached;
    private boolean loaded;

    public PolicyStore(TextFile file) {
        this.file = file;
    }

    public synchronized PolicyEnvelope good() {
        if (!loaded) {
            loaded = true;
            String text = file.read();
            if (text != null) {
                try {
                    cached = PolicyEnvelope.parse(text.getBytes(StandardCharsets.UTF_8));
                } catch (JSONException e) {
                    AgentLog.w("good policy file unreadable, ignoring");
                    cached = null;
                }
            }
        }
        return cached;
    }

    public synchronized void promote(String envelopeJson, PolicyEnvelope parsed) throws IOException {
        file.write(envelopeJson);
        cached = parsed;
        loaded = true;
    }

    public synchronized void clear() {
        file.delete();
        cached = null;
        loaded = true;
    }
}
