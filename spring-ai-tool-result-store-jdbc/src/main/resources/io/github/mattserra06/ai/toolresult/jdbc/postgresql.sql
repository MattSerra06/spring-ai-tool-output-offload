-- Uncompressed TOAST values allow SUBSTRING to fetch just the requested bytes.
-- Applies to new results. Existing rows keep their storage until they expire.
-- Avoid an exclusive table lock on every restart with initialize-schema=always.
DO '
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_attribute
        WHERE attrelid = ''ai_tool_result''::regclass AND attname = ''content'' AND attstorage = ''e''
    ) THEN
        ALTER TABLE AI_TOOL_RESULT ALTER COLUMN CONTENT SET STORAGE EXTERNAL;
    END IF;
END';
