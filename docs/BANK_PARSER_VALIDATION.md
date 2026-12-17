# Bank SMS parser validation

The prototype recognizes explicit Persian and English bank identifiers for Melli, Mellat, Saderat, Parsian, Saman, Pasargad, Tejarat and Keshavarzi. This matches the bank codes seeded by the SQL Server schema.

Unit tests exercise synthetic deposit and withdrawal messages, Persian digits, explicit rial/toman conversion, balance, date and masked card hints, raw message preservation, sender-name recognition, and conflicting bank identifiers. These are not verified real SMS templates or authenticated sender IDs. They do not establish that a real transaction occurred. Unknown or ambiguous messages must not become confirmed transactions.

Before production use: collect anonymized, consented examples for each bank and sender, validate deposit/withdrawal and variant formats, and confirm the account and Persian date parsing on those examples.
