CREATE TABLE messenger_blocks (
    blocker_id text COLLATE "C" NOT NULL,
    blocked_id text COLLATE "C" NOT NULL,
    blocked_username text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (blocker_id, blocked_id),
    CHECK (blocker_id <> blocked_id)
);

ALTER TABLE messenger_friend_requests DROP CONSTRAINT messenger_friend_requests_status_check;
ALTER TABLE messenger_friend_requests ADD CONSTRAINT messenger_friend_requests_status_check
    CHECK (status IN ('pending', 'accepted', 'rejected', 'cancelled'));
