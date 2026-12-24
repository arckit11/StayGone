# What counts as personal data, for the labels

Decided before the schemas were downloaded.

A field is **personal** if its value identifies, contacts or describes a particular person, or is something a
person wrote:

- names, email addresses, phone numbers, usernames and public handles of people;
- postal addresses and their parts, and the location or network address of a person;
- date of birth, age, gender, health and government identity numbers;
- photos and biographies of people;
- free text written by or about a person: messages, comments, ticket bodies, notes, survey answers;
- credentials and tokens that belong to a person, and bank or card details;
- device and browser fingerprints (user agent).

It is **not** personal for this purpose if it is:

- an internal key or foreign key (`id`, `user_id`): it is how records are found, not what has to be mapped;
- a time, a flag, a counter, a status or a preference;
- the name or description of a thing or an organisation (a product, a team, a company, a plan);
- content published by the operator (help articles, templates, film descriptions).
