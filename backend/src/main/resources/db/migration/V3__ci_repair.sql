-- FT-3: red CI goes back to its task. ci_rounds: automatic repair rounds used; ci_sha: the PR head that was last sent back;
-- ci_rerun_sha: the head whose CI was started again; ci_report: what failed and what the task answered, one line per round.
ALTER TABLE tasks
    ADD COLUMN ci_rounds integer DEFAULT 0,
    ADD COLUMN ci_sha text,
    ADD COLUMN ci_rerun_sha text,
    ADD COLUMN ci_report text;
