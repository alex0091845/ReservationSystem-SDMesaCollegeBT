// Look-alike characters (I, O, l, o, 0, 1) are left out so the password is easy to read and type
const UPPERCASE = "ABCDEFGHJKLMNPQRSTUVWXYZ";
const LOWERCASE = "abcdefghijkmnpqrstuvwxyz";
const DIGITS = "23456789";
const SYMBOLS = "!@#$%&*?-_=+";
const CHARACTER_SETS = [UPPERCASE, LOWERCASE, DIGITS, SYMBOLS];
const ALL_CHARACTERS = CHARACTER_SETS.join("");

// 16 characters from 68 gives about 97 bits of randomness
export const TEMPORARY_PASSWORD_LENGTH = 16;

export function generateTemporaryPassword(length = TEMPORARY_PASSWORD_LENGTH) {
    // One character from each set, so the password always mixes all four
    const characters = CHARACTER_SETS.map(pickRandomCharacter);

    while (characters.length < length) {
        characters.push(pickRandomCharacter(ALL_CHARACTERS));
    }

    // Fisher-Yates shuffle, so the guaranteed characters don't always sit at the start
    for (let i = characters.length - 1; i > 0; i--) {
        const j = getRandomIndex(i + 1);
        [characters[i], characters[j]] = [characters[j], characters[i]];
    }

    return characters.join("");
}

function pickRandomCharacter(characterSet) {
    return characterSet[getRandomIndex(characterSet.length)];
}

// Uses the browser's secure random source, never Math.random. Values past the last full
// multiple of max are thrown away, so every index is equally likely (no modulo bias).
function getRandomIndex(max) {
    const limit = Math.floor(0x100000000 / max) * max;
    const randomValue = new Uint32Array(1);

    do {
        crypto.getRandomValues(randomValue);
    } while (randomValue[0] >= limit);

    return randomValue[0] % max;
}
