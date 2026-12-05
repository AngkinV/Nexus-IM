-- ============================================================
-- Migration: 2026_12_05_companion_role_portrait
-- Purpose: A character can wear a 2D portrait when no 3D model
--          is on stage, using an image from the account's private
--          uploads. Null means no portrait was chosen.
-- Note: ddl-auto=update adds this column automatically from the
--       entity; this file documents the change for environments
--       that apply migrations manually. The column is nullable and
--       nothing existing is rewritten. Re-running it fails on the
--       first statement (column exists) and changes nothing.
-- ============================================================

ALTER TABLE companion_roles
    ADD COLUMN portrait_url TEXT NULL;
