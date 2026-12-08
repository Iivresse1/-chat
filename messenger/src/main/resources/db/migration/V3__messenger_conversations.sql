CREATE TABLE messenger_conversations (
    id uuid PRIMARY KEY,
    user_low text COLLATE "C" NOT NULL,
    user_high text COLLATE "C" NOT NULL,
    username_low text NOT NULL,
    username_high text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    last_cursor bigint NOT NULL DEFAULT 0,
    read_low bigint NOT NULL DEFAULT 0,
    read_high bigint NOT NULL DEFAULT 0,
    UNIQUE (user_low, user_high),
    CHECK (user_low < user_high),
    CHECK (read_low BETWEEN 0 AND last_cursor AND read_high BETWEEN 0 AND last_cursor)
);

CREATE INDEX messenger_conversations_by_high ON messenger_conversations (user_high);

CREATE TABLE messenger_messages (
    conversation_id uuid NOT NULL REFERENCES messenger_conversations (id),
    cursor bigint NOT NULL CHECK (cursor > 0),
    id uuid NOT NULL UNIQUE,
    sender_id text NOT NULL,
    client_message_id uuid NOT NULL,
    text text NOT NULL CHECK (char_length(text) BETWEEN 1 AND 4000),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (conversation_id, cursor),
    UNIQUE (conversation_id, sender_id, client_message_id)
);
