"""The rules: names and formats. Each field is "personal", "not" personal, or "unclear"."""
import re

# Tables whose rows are people, so that a bare "name" in them is a person's name.
PEOPLE = {"user", "users", "contact", "contacts", "customer", "customers", "profile", "profiles", "member",
          "members", "account", "accounts", "employee", "employees", "person", "people", "author", "authors",
          "subscriber", "subscribers", "patient", "patients", "passenger", "passengers", "attendee", "attendees",
          "recipient", "recipients", "staff", "actor", "actors", "lead", "leads"}

# A name ending in one of these describes something about a value, not the value: email_verified_at, phone_count.
ABOUT = {"at", "on", "id", "ids", "count", "enabled", "disabled", "verified", "status", "type", "kind", "sent",
         "preference", "preferences", "settings", "setting", "template", "required", "confirmed", "visible",
         "allowed", "limit", "format", "mode", "expiry", "expires", "attempts"}

# (category, words any one of which is enough)
BY_NAME = [
    ("email", {"email", "emails", "mail"}),
    ("phone", {"phone", "mobile", "telephone", "msisdn", "whatsapp", "fax"}),
    ("name", {"firstname", "lastname", "fullname", "surname", "fname", "lname", "nickname", "username"}),
    ("address", {"address", "street", "postcode", "zipcode", "zip", "pincode", "postal"}),
    ("date of birth", {"dob", "birth", "birthday", "birthdate"}),
    ("government id", {"aadhaar", "aadhar", "passport", "ssn", "voter"}),
    ("network address", {"ip", "ipaddress", "ipv4", "ipv6"}),
    ("gender", {"gender", "sex"}),
    ("payment", {"iban", "upi", "cardholder"}),
    ("credential", {"password", "passwd"}),
    ("picture", {"avatar", "selfie"}),
    ("about a person", {"bio", "biography"}),
]

# Pairs of words that name personal data together.
BY_PAIR = [
    ("name", {"first", "name"}), ("name", {"last", "name"}), ("name", {"full", "name"}),
    ("name", {"middle", "name"}), ("name", {"display", "name"}), ("name", {"user", "name"}),
    ("address", {"address", "line"}), ("device", {"user", "agent"}), ("government id", {"national", "id"}),
    ("government id", {"tax", "id"}), ("payment", {"card", "number"}), ("payment", {"account", "number"}),
    ("payment", {"bank", "account"}), ("contact", {"contact", "number"}),
]

# Never personal, whatever else: keys, times, flags and counters.
PLAIN = {"id", "uuid", "created", "updated", "deleted", "version", "position", "count", "status", "type", "kind",
         "enabled", "disabled", "visibility", "color", "colour", "order", "priority", "size", "width", "height"}

VALUES = [
    ("email", re.compile(r"^[^@\s]+@[^@\s]+\.[A-Za-z]{2,}$")),
    ("phone", re.compile(r"^(\+91[\s-]?|0)?[6-9]\d{4}[\s-]?\d{5}$")),
    ("government id", re.compile(r"^\d{4}\s\d{4}\s\d{4}$")),          # Aadhaar
    ("government id", re.compile(r"^[A-Z]{3}[PCHFATBLJG][A-Z]\d{4}[A-Z]$")),   # PAN
    ("network address", re.compile(r"^((25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(25[0-5]|2[0-4]\d|1?\d?\d)$")),
]


def words(name: str) -> list[str]:
    """"lastSignInIP" and "last_sign_in_ip" both give last, sign, in, ip."""
    spaced = re.sub(r"([a-z0-9])([A-Z])", r"\1 \2", re.sub(r"([A-Z]+)([A-Z][a-z])", r"\1 \2", name))
    return [word.lower() for word in re.split(r"[^A-Za-z0-9]+", spaced) if word]


def classify(table: str, name: str, type_: str = "", samples: list[str] | None = None) -> tuple[str, str]:
    """@return (verdict, category): verdict is "personal", "not" or "unclear" """
    values = [value.strip() for value in samples or [] if value and value.strip()]
    for category, pattern in VALUES:
        if values and sum(bool(pattern.match(value)) for value in values) >= 0.8 * len(values):
            return "personal", category

    parts = words(name)
    if not parts:
        return "unclear", ""
    kind = type_.lower()
    if kind.startswith("bool") or (len(parts) > 1 and parts[-1] in ABOUT) or parts[0] in {"is", "has", "allow"}:
        # "national_id" and "tax_id" end in "id" but are the value itself.
        for category, pair in BY_PAIR:
            if pair <= set(parts) and parts[-1] == "id" and category == "government id":
                return "personal", category
        return "not", ""
    present = set(parts)
    for category, pair in BY_PAIR:
        if pair <= present:
            return "personal", category
    for category, any_of in BY_NAME:
        if any_of & present:
            return "personal", category
    if parts == ["name"] and set(words(table)) & PEOPLE:
        return "personal", "name"
    if len(parts) == 1 and parts[0] in PLAIN or parts[-1] in {"id", "at"}:
        return "not", ""
    return "unclear", ""
