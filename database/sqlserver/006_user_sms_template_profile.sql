-- Additive template-profile storage. No existing transactions or device settings are changed.
SET XACT_ABORT ON;
BEGIN TRANSACTION;
IF OBJECT_ID(N'finance.UserSmsTemplateProfile', N'U') IS NULL
BEGIN
    CREATE TABLE finance.UserSmsTemplateProfile (
        UserId UNIQUEIDENTIFIER NOT NULL CONSTRAINT PK_UserSmsTemplateProfile PRIMARY KEY,
        Revision BIGINT NOT NULL,
        SchemaVersion INT NOT NULL,
        PayloadCipher VARBINARY(MAX) NOT NULL,
        UpdatedByDeviceId UNIQUEIDENTIFIER NOT NULL,
        UpdatedAtUtc DATETIME2(3) NOT NULL CONSTRAINT DF_UserSmsTemplateProfile_Updated DEFAULT SYSUTCDATETIME(),
        CONSTRAINT FK_UserSmsTemplateProfile_User FOREIGN KEY (UserId) REFERENCES finance.AppUser(UserId),
        CONSTRAINT FK_UserSmsTemplateProfile_Device FOREIGN KEY (UpdatedByDeviceId, UserId)
            REFERENCES finance.Device(DeviceId, UserId),
        CONSTRAINT CK_UserSmsTemplateProfile_Revision CHECK (Revision BETWEEN 1 AND 9007199254740991),
        CONSTRAINT CK_UserSmsTemplateProfile_Schema CHECK (SchemaVersion = 1)
    );
END;
COMMIT TRANSACTION;
