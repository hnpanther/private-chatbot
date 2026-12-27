package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.repository.ChatBotRepository;
import com.hnp.privatechatbot.util.OtpCryptoUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Keeps the model keys of chatbots encrypted in the database with AES-256-GCM, so a database backup contains no
 * readable key. The encryption key comes only from the environment and is separate from the OTP key.
 *
 * <p>Without any key the values stay as typed, and a warning is logged. The default key is public, so its use is
 * reported at every start. Losing the environment key makes
 * the stored keys unreadable, and an administrator must then enter them again.
 */
@Component
@Slf4j
public class ModelKeyCipher {

    private static final String PREFIX = "enc:v1:";

    private final ChatBotRepository chatBots;
    private final byte[] key;
    private final boolean publicKey;

    public ModelKeyCipher(ChatBotRepository chatBots, @Value("${app.llm.key-encryption-key:}") String configured) {
        this.chatBots = chatBots;
        this.publicKey = configured != null && configured.startsWith("pcb-default-");
        this.key = configured == null || configured.isBlank() ? null : OtpCryptoUtil.deriveKey32("model-key:" + configured.trim());
    }

    /** Encrypts a typed key. A blank value and a value that is already encrypted are returned unchanged. */
    public String encrypt(String value) {
        if (value == null || value.isBlank() || value.startsWith(PREFIX) || key == null) {
            return value;
        }
        return OtpCryptoUtil.encryptSecret(key, value.trim());
    }

    /** Returns the usable key. A plain value from before the encryption is returned unchanged. */
    public String decrypt(String stored) {
        if (stored == null || !stored.startsWith(PREFIX)) {
            return stored;
        }
        if (key == null) {
            throw new IllegalStateException("The model key is encrypted, but APP_MODEL_KEY_ENCRYPTION_KEY is not set");
        }
        try {
            return OtpCryptoUtil.decryptSecret(key, stored);
        } catch (IllegalStateException e) {
            // The cause is left out, because the shared helper names another secret in its message.
            throw new IllegalStateException("The model key was encrypted with another APP_MODEL_KEY_ENCRYPTION_KEY. "
                    + "Restore that value or enter the model key again");
        }
    }

    /** Encrypts keys saved before the encryption was enabled, and names chatbots whose key cannot be read. */
    @EventListener(ApplicationReadyEvent.class)
    public void encryptExisting() {
        if (publicKey) {
            log.warn("APP_MODEL_KEY_ENCRYPTION_KEY is not set. Model keys are encrypted with the value from the source code, "
                    + "which protects nobody who has the code. Set your own value before production");
        }
        try {
            int plain = 0;
            for (var bot : chatBots.findAll()) {
                String stored = bot.getLlmApiKey();
                if (stored == null || stored.isBlank()) continue;
                if (!stored.startsWith(PREFIX)) {
                    // The condition on the old value keeps a key that an administrator saves at the same moment.
                    if (key == null) plain++;
                    else if (chatBots.replaceModelKey(bot.getId(), stored, encrypt(stored)) > 0) {
                        log.info("Model key encrypted: chatbotId={}", bot.getId());
                    }
                    continue;
                }
                try {
                    decrypt(stored);
                } catch (IllegalStateException e) {
                    log.error("Model key unreadable: chatbotId={}, reason={}", bot.getId(), e.getMessage());
                }
            }
            if (plain > 0) {
                log.warn("{} model keys are stored in plain text. Set APP_MODEL_KEY_ENCRYPTION_KEY to encrypt them", plain);
            }
        } catch (RuntimeException e) {
            log.error("Model keys could not be checked", e);
        }
    }
}
