-- Additive migration: retain existing events; no automatic account assignments.
SET XACT_ABORT ON;
BEGIN TRANSACTION;

ALTER TABLE finance.Account ADD LabelCipher VARBINARY(MAX) NULL;
ALTER TABLE finance.SmsTransaction ADD AccountHintCipher VARBINARY(MAX) NULL,
    AccountConfirmedAtUtc DATETIME2(3) NULL,
    AccountConfirmedOccurredAtUtc DATETIME2(3) NULL;
-- Compile the constraint after the new columns exist, in the same transaction.
EXEC(N'ALTER TABLE finance.SmsTransaction ADD CONSTRAINT CK_Transaction_AccountConfirmation
    CHECK ((AccountConfirmedAtUtc IS NULL AND AccountConfirmedOccurredAtUtc IS NULL)
        OR (AccountConfirmedAtUtc IS NOT NULL AND AccountId IS NOT NULL))');

ALTER TABLE finance.AccountBalance ADD HasConflict BIT NOT NULL
    CONSTRAINT DF_AccountBalance_HasConflict DEFAULT (0);
-- A snapshot must reference a transaction belonging to the very same account.
ALTER TABLE finance.SmsTransaction ADD CONSTRAINT UQ_Transaction_AccountSource UNIQUE (AccountId, TransactionId);
ALTER TABLE finance.AccountBalance ADD CONSTRAINT FK_Balance_AccountSource
    FOREIGN KEY (AccountId, SourceTransactionId) REFERENCES finance.SmsTransaction(AccountId, TransactionId);

COMMIT TRANSACTION;
