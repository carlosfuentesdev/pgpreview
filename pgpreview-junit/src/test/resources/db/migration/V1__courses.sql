CREATE TABLE course (
    id       int PRIMARY KEY,
    topics   text NOT NULL,
    settings jsonb
);
INSERT INTO course VALUES
    (12, 'Git, Docker, Continuous integration, Testing', '{"seats": 30}'),
    (15, 'HTML, CSS, JavaScript', '{"seats": 30}');
CREATE TABLE teacher (id int PRIMARY KEY, name text);
