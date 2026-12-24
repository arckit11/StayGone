"""Example fields the model compares against. Written from general knowledge, not from the schemas it is scored on."""

PERSONAL = [
    ("users", "given name"), ("customers", "family name"), ("contacts", "how to reach this person"),
    ("users", "email address"), ("subscribers", "mobile number"), ("employees", "home address"),
    ("addresses", "city"), ("orders", "shipping recipient"), ("orders", "billing street"),
    ("patients", "date of birth"), ("patients", "blood group"), ("patients", "diagnosis notes"),
    ("messages", "body"), ("messages", "content"), ("comments", "text written by the user"),
    ("tickets", "description of the problem"), ("tickets", "subject"), ("chat_messages", "message text"),
    ("notes", "note about the customer"), ("reviews", "review text"), ("feedback", "answer"),
    ("survey_responses", "response data"), ("profiles", "about me"), ("profiles", "headline"),
    ("profiles", "profile picture url"), ("profiles", "social media handle"), ("profiles", "website"),
    ("users", "login"), ("users", "password hash"), ("sessions", "device fingerprint"),
    ("sessions", "location"), ("events", "visitor city"), ("events", "latitude"),
    ("payments", "billing details"), ("payments", "last four digits of card"), ("signatures", "signature image"),
    ("kyc", "identity document number"), ("contacts", "custom attributes of the contact"),
    ("audit_log", "actor email"), ("invitations", "invitee"), ("authentications", "access token of the user"),
    ("applicants", "resume"), ("bookings", "guest details"),
]

NOT_PERSONAL = [
    ("products", "title"), ("products", "description"), ("products", "price"), ("products", "stock keeping unit"),
    ("orders", "total amount"), ("orders", "currency"), ("orders", "state"), ("teams", "team name"),
    ("organisations", "company name"), ("workspaces", "slug"), ("projects", "project description"),
    ("categories", "label"), ("tags", "tag name"), ("channels", "channel name"), ("settings", "value"),
    ("settings", "configuration json"), ("features", "feature flag"), ("plans", "plan name"),
    ("articles", "published article body"), ("pages", "html"), ("templates", "template content"),
    ("files", "mime type"), ("files", "size in bytes"), ("files", "storage key"), ("jobs", "queue"),
    ("jobs", "arguments"), ("jobs", "error message"), ("webhooks", "endpoint url"), ("webhooks", "events"),
    ("events", "event name"), ("events", "page path"), ("events", "referrer domain"), ("events", "browser"),
    ("events", "operating system"), ("users", "role"), ("users", "locale"), ("users", "theme"),
    ("users", "points"), ("users", "sign in counter"), ("bookings", "start time"), ("bookings", "duration"),
    ("subscriptions", "external subscription reference"), ("payments", "payment provider"),
    ("domains", "domain"), ("reports", "query"), ("polls", "option"), ("versions", "checksum"),
    ("integrations", "provider"), ("inventory", "quantity"), ("films", "rating"),
]
