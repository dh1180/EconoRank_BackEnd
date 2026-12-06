CREATE TABLE observation_v10 (
  country_code VARCHAR(3) REFERENCES country(code),
  indicator_code VARCHAR(32) REFERENCES indicator(code),
  reference_year INTEGER NOT NULL,
  amount NUMERIC(30,4) NOT NULL,
  release_id VARCHAR(50) NOT NULL REFERENCES dataset_release(id),
  provider VARCHAR(16) NOT NULL DEFAULT 'imf',
  observation_status VARCHAR(20) NOT NULL DEFAULT 'ACTUAL',
  PRIMARY KEY(country_code, indicator_code, reference_year, provider)
);

INSERT INTO observation_v10(country_code, indicator_code, reference_year, amount, release_id, provider, observation_status)
  SELECT country_code, indicator_code, reference_year, amount, release_id, provider, observation_status FROM observation;

DROP TABLE observation;
ALTER TABLE observation_v10 RENAME TO observation;
CREATE INDEX observation_ranking ON observation(provider, indicator_code, reference_year, amount DESC);

CREATE TABLE matchup_vote (
  topic_key VARCHAR(80) NOT NULL,
  voter_key VARCHAR(64) NOT NULL,
  choice VARCHAR(40) NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (topic_key, voter_key)
);
CREATE INDEX matchup_vote_topic ON matchup_vote(topic_key, choice);

CREATE TABLE matchup_comment (
  id VARCHAR(36) PRIMARY KEY,
  topic_key VARCHAR(80) NOT NULL,
  author_id VARCHAR(36) REFERENCES member(id),
  guest_name VARCHAR(40),
  country_code VARCHAR(3),
  body VARCHAR(500) NOT NULL,
  language VARCHAR(8) NOT NULL DEFAULT 'en',
  status VARCHAR(12) NOT NULL DEFAULT 'VISIBLE',
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX matchup_comment_topic ON matchup_comment(topic_key, status, created_at DESC);
