CREATE TABLE messenger_profiles (
    user_id text PRIMARY KEY,
    nickname varchar(64),
    signature varchar(160) NOT NULL DEFAULT '',
    avatar bytea
);
