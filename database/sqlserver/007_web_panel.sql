-- Development migration: separate browser credentials and sessions, preserve device profiles.
SET XACT_ABORT ON;
BEGIN TRANSACTION;
IF OBJECT_ID(N'finance.WebCredential', N'U') IS NULL
BEGIN
    CREATE TABLE finance.WebCredential (
        UserId UNIQUEIDENTIFIER NOT NULL CONSTRAINT PK_WebCredential PRIMARY KEY,
        LoginName VARCHAR(32) NOT NULL CONSTRAINT UQ_WebCredential_Login UNIQUE,
        PasswordSalt BINARY(16) NOT NULL,
        PasswordHash BINARY(32) NOT NULL,
        PasswordScheme VARCHAR(16) NOT NULL CONSTRAINT DF_WebCredential_Scheme DEFAULT 'scrypt-v1',
        IsActive BIT NOT NULL CONSTRAINT DF_WebCredential_Active DEFAULT 1,
        FailedAttempts SMALLINT NOT NULL CONSTRAINT DF_WebCredential_Failed DEFAULT 0,
        LockedUntilUtc DATETIME2(3) NULL,
        CONSTRAINT FK_WebCredential_User FOREIGN KEY(UserId) REFERENCES finance.AppUser(UserId),
        CONSTRAINT CK_WebCredential_Scheme CHECK(PasswordScheme='scrypt-v1'),
        CONSTRAINT CK_WebCredential_Failed CHECK(FailedAttempts BETWEEN 0 AND 5)
    );
END;
IF OBJECT_ID(N'finance.WebSession', N'U') IS NULL
BEGIN
    CREATE TABLE finance.WebSession (
        TokenHash BINARY(32) NOT NULL CONSTRAINT PK_WebSession PRIMARY KEY,
        UserId UNIQUEIDENTIFIER NOT NULL,
        CreatedAtUtc DATETIME2(3) NOT NULL CONSTRAINT DF_WebSession_Created DEFAULT SYSUTCDATETIME(),
        ExpiresAtUtc DATETIME2(3) NOT NULL,
        CONSTRAINT FK_WebSession_Credential FOREIGN KEY(UserId) REFERENCES finance.WebCredential(UserId),
        CONSTRAINT CK_WebSession_Expiry CHECK(ExpiresAtUtc > CreatedAtUtc)
    );
    CREATE INDEX IX_WebSession_User ON finance.WebSession(UserId);
END;
IF COL_LENGTH(N'finance.UserSmsTemplateProfile', N'UpdatedVia') IS NULL
BEGIN
    ALTER TABLE finance.UserSmsTemplateProfile DROP CONSTRAINT FK_UserSmsTemplateProfile_Device;
    ALTER TABLE finance.UserSmsTemplateProfile ALTER COLUMN UpdatedByDeviceId UNIQUEIDENTIFIER NULL;
    ALTER TABLE finance.UserSmsTemplateProfile ADD CONSTRAINT FK_UserSmsTemplateProfile_Device
        FOREIGN KEY(UpdatedByDeviceId,UserId) REFERENCES finance.Device(DeviceId,UserId);
    ALTER TABLE finance.UserSmsTemplateProfile ADD UpdatedVia VARCHAR(8) NOT NULL
        CONSTRAINT DF_UserSmsTemplateProfile_Via DEFAULT 'DEVICE' WITH VALUES;
    EXEC(N'ALTER TABLE finance.UserSmsTemplateProfile ADD CONSTRAINT CK_UserSmsTemplateProfile_Actor CHECK(
        (UpdatedVia=''DEVICE'' AND UpdatedByDeviceId IS NOT NULL) OR
        (UpdatedVia=''WEB'' AND UpdatedByDeviceId IS NULL))');
END;
COMMIT TRANSACTION;
