package com.iivresse.chat.messenger;

import java.util.UUID;

/** Subscribe with a transactional event listener in the AFTER_COMMIT phase. */
public record MessageCommitted(UUID conversationId, UUID messageId, long cursor, String senderId, String recipientId) {}
