-- The position of each case in its run, zero-based, in the order the client sent it. The cases of
-- one upload share a created_at, so sorting by it left their order random. New rows get the
-- position from the server. For existing rows the original order is lost, so they are numbered in
-- the order the server returned them so far: created_at, then id.
ALTER TABLE item_results ADD COLUMN position INTEGER;

WITH numbered AS (
    SELECT id, ROW_NUMBER() OVER (PARTITION BY run_id ORDER BY created_at, id) - 1 AS position
    FROM item_results
)
UPDATE item_results AS item
SET position = numbered.position
FROM numbered
WHERE item.id = numbered.id;

ALTER TABLE item_results ALTER COLUMN position SET NOT NULL;
