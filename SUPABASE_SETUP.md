# Supabase Setup Guide for Ved (Large File Attachments)

Ved uses **Supabase Storage** to offload large attachments (files larger than the 15 MB inline Gemini request budget, such as large videos or binary files) and **Supabase Anonymous Authentication** so each device has an isolated, private storage folder without requiring user accounts.

Because external cloud infrastructure cannot be provisioned automatically from the Android codebase, complete these one-time manual steps in your Supabase project:

---

## 1. Create a Supabase Project
1. Sign in at [https://supabase.com/dashboard](https://supabase.com/dashboard) and click **New project**.
2. Choose your organization, project name (e.g., `ved-attachments`), database password, and region.
3. Wait for the project to finish provisioning.

## 2. Enable Anonymous Sign-Ins
1. In your Supabase Dashboard, go to **Authentication → Providers** (or **Authentication → Sign In / Providers**).
2. Enable **Allow anonymous sign-ins** (`Anonymous Sign-Ins`).
3. Save changes.
   - *Why:* Ved calls `supabase.auth.signInAnonymously()` on launch and scopes every upload to `<anonymous_user_id>/<attachment_id>/<filename>`.

## 3. Create the `chat-attachments` Bucket & Apply RLS Policies
1. In your Supabase Dashboard, open **SQL Editor → New query**.
2. Copy and paste the full contents of `supabase/migrations/001_chat_attachments_storage.sql` from this repository:
   - Creates the private `chat-attachments` storage bucket (500 MB file size limit; note Supabase free-tier projects enforce a 50 MB standard upload cap).
   - Enables Row Level Security (RLS) on `storage.objects`.
   - Restricts `INSERT`, `SELECT`, `UPDATE`, and `DELETE` so each anonymous user can only access objects stored under their own `auth.uid()` folder prefix.
3. Click **Run** and verify it succeeds with zero errors.
4. *(Optional check)* Open **Storage** in the dashboard and verify the `chat-attachments` bucket appears (marked private).

## 4. Configure Project Secrets
1. In your Supabase Dashboard, go to **Project Settings → API** (or **Settings → Data API / API Keys**) and copy:
   - **Project URL** (looks like `https://abcdefghijklmno.supabase.co`)
   - **anon / public key** (your client-safe publishable/anon key)
2. Add both secrets where you build the app:
   - **GitHub Actions CI Builds** (used by `.github/workflows/android-build.yml`):
     - Open your GitHub repository → **Settings → Secrets and variables → Actions → New repository secret**.
     - Add `SUPABASE_URL` with your Supabase Project URL.
     - Add `SUPABASE_ANON_KEY` with your Supabase anon/public key.
   - **AI Studio Builds**:
     - Enter `SUPABASE_URL` and `SUPABASE_ANON_KEY` in the **Secrets panel in AI Studio**.

## 5. How Large Files Flow at Runtime
- **≤ 4 MB:** Sent directly as inline base64 data to Gemini.
- **4 MB – 15 MB:** Uploaded via the **Gemini Files API** (`fileData.fileUri`) and cached for up to 48 hours.
- **> 15 MB (up to 500 MB):** Uploaded in the background to **Supabase Storage** (`chat-attachments`) with live progress & retry UI, stored via `storageUrl` on `MessageAttachmentEntity`, and uploaded to **Gemini Files API** when dispatched to Gemini. If Supabase upload is not configured or fails, Gemini requests automatically fall back to the Gemini Files API directly.
- **`.zip` archives:** Stream-extracted locally with Zip-Slip path traversal protection and noisy VCS/build directory filtering (`node_modules`, `.git`, `dist`, `build`, etc.) into individual attachments — supporting full codebases with hundreds of files.
