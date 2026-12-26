/** Someone on the sign-in list of the till. */
export interface TillPerson {
  id: string;
  firstName?: string | null;
  lastName?: string | null;
  email?: string | null;
}

const same = (a?: string | null, b?: string | null) => (a ?? '').trim().toLowerCase() === (b ?? '').trim().toLowerCase();

/**
 * The name on the sign-in list: the first name, as short as it was. When a colleague has the same one, the last name
 * comes with it (or the beginning of the email when there is none or it is the same too). Two buttons "Sarah" looked
 * alike, and the PIN typed on the wrong one counts towards the lock of the other person.
 */
export function tillName(person: TillPerson, staff: TillPerson[]): string {
  const first = (person.firstName ?? '').trim();
  const twins = staff.filter((s) => s.id !== person.id && same(s.firstName, first));
  if (twins.length === 0) return first;
  const last = (person.lastName ?? '').trim();
  const mail = (person.email ?? '').split('@')[0];
  if (!last || twins.some((s) => same(s.lastName, last))) return [first, last, mail && `(${mail})`].filter(Boolean).join(' ');
  return `${first} ${last}`;
}
