CREATE TABLE messenger_friend_requests (
    id uuid PRIMARY KEY,
    sender_id text COLLATE "C" NOT NULL,
    sender_username text NOT NULL,
    recipient_id text COLLATE "C" NOT NULL,
    recipient_username text NOT NULL,
    user_low text COLLATE "C" GENERATED ALWAYS AS (least(sender_id, recipient_id)) STORED,
    user_high text COLLATE "C" GENERATED ALWAYS AS (greatest(sender_id, recipient_id)) STORED,
    status text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'accepted', 'rejected')),
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK (sender_id <> recipient_id)
);

CREATE UNIQUE INDEX messenger_one_pending_friend_request
    ON messenger_friend_requests (user_low, user_high) WHERE status = 'pending';
CREATE INDEX messenger_pending_friend_requests_by_sender
    ON messenger_friend_requests (sender_id) WHERE status = 'pending';
CREATE INDEX messenger_pending_friend_requests_by_recipient
    ON messenger_friend_requests (recipient_id) WHERE status = 'pending';


CREATE TABLE messenger_friendships (
    user_low text COLLATE "C" NOT NULL,
    user_high text COLLATE "C" NOT NULL,
    username_low text NOT NULL,
    username_high text NOT NULL,
    PRIMARY KEY (user_low, user_high),
    CHECK (user_low < user_high)
);

CREATE INDEX messenger_friendships_by_high_user ON messenger_friendships (user_high);
