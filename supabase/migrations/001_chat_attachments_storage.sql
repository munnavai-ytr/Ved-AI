-- Ved Large-File Attachment Storage Bucket & Row Level Security (RLS) Policies
-- Run this script in your Supabase Dashboard -> SQL Editor.
-- Prerequisite: Enable "Anonymous Sign-Ins" under Authentication -> Providers.

-- 1. Create the private storage bucket for large chat attachments (500 MB per-object cap;
--    note that Supabase free-tier projects cap standard uploads at 50 MB).
INSERT INTO storage.buckets (id, name, public, file_size_limit)
VALUES ('chat-attachments', 'chat-attachments', false, 524288000)
ON CONFLICT (id) DO UPDATE
SET public = EXCLUDED.public,
    file_size_limit = EXCLUDED.file_size_limit;

-- 2. Enable RLS on storage.objects (already enabled by default in Supabase, safe to repeat).
ALTER TABLE storage.objects ENABLE ROW LEVEL SECURITY;

-- 3. Drop old policies if re-running this migration.
DROP POLICY IF EXISTS "Users can upload own chat attachments" ON storage.objects;
DROP POLICY IF EXISTS "Users can read own chat attachments" ON storage.objects;
DROP POLICY IF EXISTS "Users can update own chat attachments" ON storage.objects;
DROP POLICY IF EXISTS "Users can delete own chat attachments" ON storage.objects;

-- 4. Scoped policies: every object path MUST be prefixed with `<auth.uid()>/<attachment_id>/<filename>`.
--    Supabase anonymous sign-ins receive the `authenticated` role with a unique `auth.uid()`.
CREATE POLICY "Users can upload own chat attachments"
ON storage.objects
FOR INSERT
TO authenticated
WITH CHECK (
  bucket_id = 'chat-attachments'
  AND (storage.foldername(name))[1] = auth.uid()::text
);

CREATE POLICY "Users can read own chat attachments"
ON storage.objects
FOR SELECT
TO authenticated
USING (
  bucket_id = 'chat-attachments'
  AND (storage.foldername(name))[1] = auth.uid()::text
);

CREATE POLICY "Users can update own chat attachments"
ON storage.objects
FOR UPDATE
TO authenticated
USING (
  bucket_id = 'chat-attachments'
  AND (storage.foldername(name))[1] = auth.uid()::text
)
WITH CHECK (
  bucket_id = 'chat-attachments'
  AND (storage.foldername(name))[1] = auth.uid()::text
);

CREATE POLICY "Users can delete own chat attachments"
ON storage.objects
FOR DELETE
TO authenticated
USING (
  bucket_id = 'chat-attachments'
  AND (storage.foldername(name))[1] = auth.uid()::text
);
