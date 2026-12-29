-- Add user-owned bank catalog entries; existing bank codes and transaction FKs remain valid.
SET XACT_ABORT ON;
BEGIN TRANSACTION;
IF COL_LENGTH(N'finance.Bank',N'OwnerUserId') IS NULL
BEGIN
    ALTER TABLE finance.Bank ADD OwnerUserId UNIQUEIDENTIFIER NULL;
    EXEC(N'ALTER TABLE finance.Bank ADD CONSTRAINT FK_Bank_Owner
        FOREIGN KEY(OwnerUserId) REFERENCES finance.AppUser(UserId)');
    EXEC(N'ALTER TABLE finance.Bank ADD CONSTRAINT CK_Bank_CustomOwner CHECK(
        (OwnerUserId IS NULL AND BankCode NOT LIKE ''CUSTOM%'') OR
        (OwnerUserId IS NOT NULL AND BankCode LIKE ''CUSTOM%'' AND LEN(BankCode)=32))');
    EXEC(N'CREATE INDEX IX_Bank_Owner ON finance.Bank(OwnerUserId,BankCode)');
END;
COMMIT TRANSACTION;
