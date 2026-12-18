SET XACT_ABORT ON;
BEGIN TRANSACTION;
CREATE TABLE finance.DeviceEnrollment (
    TokenHash BINARY(32) NOT NULL PRIMARY KEY,
    UserId UNIQUEIDENTIFIER NOT NULL REFERENCES finance.AppUser(UserId),
    ExpiresAtUtc DATETIME2(3) NOT NULL,
    UsedAtUtc DATETIME2(3) NULL
);
CREATE TABLE finance.DeviceRefresh (
    TokenHash BINARY(32) NOT NULL PRIMARY KEY,
    DeviceId UNIQUEIDENTIFIER NOT NULL REFERENCES finance.Device(DeviceId),
    ExpiresAtUtc DATETIME2(3) NOT NULL,
    UsedAtUtc DATETIME2(3) NULL
);
CREATE INDEX IX_DeviceRefresh_Device ON finance.DeviceRefresh(DeviceId);
COMMIT;
