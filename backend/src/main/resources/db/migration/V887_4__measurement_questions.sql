-- Site measurements, step 3 (ADR-S111): sales sends a sheet back with a question. The question opens a new version, like
-- every correction; the submitted one stays. New nullable columns only, no row is changed.
--
-- 887.4 for the reason given in V887_2: V888-V899 are reserved and Flyway applies versions in order.

ALTER TABLE "SalesMeasurementVersion"
    -- Who asked. Empty: the correction was started by the person who makes it. The question is "correctionReason".
    ADD COLUMN "askedById" TEXT,
    -- The rows it is about, as they were in the submitted version: [{group, row, sideA, sideB, pieces, label}].
    ADD COLUMN "askedRows" JSONB,
    -- What the technician says to it, given when the version is submitted.
    ADD COLUMN answer      TEXT,
    ADD CONSTRAINT "SalesMeasurementVersion_question" CHECK (
        "askedById" IS NOT NULL OR ("askedRows" IS NULL AND answer IS NULL));
ALTER TABLE "SalesMeasurementVersion" ADD CONSTRAINT "SalesMeasurementVersion_question_later" CHECK (
    "askedById" IS NULL OR "versionNo" > 1);
