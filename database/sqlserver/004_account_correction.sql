-- Additive migration; no transaction is moved or removed during migration.
SET XACT_ABORT ON;
BEGIN TRANSACTION;

ALTER TABLE finance.SmsTransaction ADD AssignmentRevision BIGINT NOT NULL
    CONSTRAINT DF_Transaction_AssignmentRevision DEFAULT (0);
EXEC(N'ALTER TABLE finance.SmsTransaction ADD CONSTRAINT CK_Transaction_AssignmentRevision
    CHECK (AssignmentRevision >= 0)');
EXEC(N'CREATE INDEX IX_Transaction_ConfirmedAccountTime ON finance.SmsTransaction
    (AccountId,AccountConfirmedOccurredAtUtc DESC,TransactionId DESC)
    INCLUDE(UserId,ParseStatus,AccountConfirmedAtUtc,BalanceIrr)
    WHERE AccountId IS NOT NULL AND AccountConfirmedOccurredAtUtc IS NOT NULL');

ALTER TABLE finance.SmsTransaction ADD CONSTRAINT UQ_Transaction_IdUser UNIQUE (TransactionId,UserId);

CREATE TABLE finance.AccountCorrectionAudit (
    TransactionId BIGINT NOT NULL,
    AssignmentRevision BIGINT NOT NULL,
    UserId UNIQUEIDENTIFIER NOT NULL,
    DeviceId UNIQUEIDENTIFIER NOT NULL,
    PreviousAccountId UNIQUEIDENTIFIER NOT NULL,
    DestinationAccountId UNIQUEIDENTIFIER NULL,
    PreviousConfirmedOccurredAtUtc DATETIME2(3) NULL,
    ChangedAtUtc DATETIME2(3) NOT NULL DEFAULT SYSUTCDATETIME(),
    CONSTRAINT PK_AccountCorrectionAudit PRIMARY KEY(TransactionId,AssignmentRevision),
    CONSTRAINT FK_Correction_Transaction FOREIGN KEY(TransactionId,UserId) REFERENCES finance.SmsTransaction(TransactionId,UserId),
    CONSTRAINT FK_Correction_Device FOREIGN KEY(DeviceId,UserId) REFERENCES finance.Device(DeviceId,UserId),
    CONSTRAINT FK_Correction_PreviousAccount FOREIGN KEY(PreviousAccountId,UserId) REFERENCES finance.Account(AccountId,UserId),
    CONSTRAINT FK_Correction_DestinationAccount FOREIGN KEY(DestinationAccountId,UserId) REFERENCES finance.Account(AccountId,UserId),
    CONSTRAINT CK_Correction_DifferentAccount CHECK(DestinationAccountId IS NULL OR DestinationAccountId <> PreviousAccountId)
);

COMMIT TRANSACTION;
