-- Additive, rerunnable bank catalog migration. No existing records are modified or removed.
SET XACT_ABORT ON;
BEGIN TRANSACTION;
IF NOT EXISTS (SELECT 1 FROM finance.Bank WITH (UPDLOCK, HOLDLOCK) WHERE BankCode = 'REFAH')
    INSERT INTO finance.Bank (BankCode, DisplayNameFa) VALUES ('REFAH', N'رفاه');
COMMIT TRANSACTION;
