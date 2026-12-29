CREATE TABLE course (
    id     int PRIMARY KEY,
    title  text NOT NULL,
    topics text NOT NULL
);

CREATE TABLE student (
    id     int PRIMARY KEY,
    email  text NOT NULL,
    active boolean NOT NULL DEFAULT true
);

CREATE TABLE enrolment (
    student_id int REFERENCES student ON DELETE CASCADE,
    course_id  int REFERENCES course,
    PRIMARY KEY (student_id, course_id)
);
