package org.ry007.agent.pairing;

/** Шифрование секретов на устройстве. */
public interface SecretBox {
    byte[] seal(byte[] plain) throws Exception;
    byte[] open(byte[] sealed) throws Exception;
}
