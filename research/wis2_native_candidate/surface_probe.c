#include <math.h>
#include <stdio.h>
#include <string.h>

#include "eccodes.h"

#define MAX_MESSAGE_BYTES 4096U

/* Research candidate: the only admitted template has two non-nested delayed
 * replication factors, each eight bits in pinned WMO table 28. No generic
 * descriptor trees or multi-subset messages are admitted. */
static int one_long(codes_handle* h, const char* key, long expected)
{
    size_t count = 0;
    long value = 0;
    return codes_get_size(h, key, &count) == CODES_SUCCESS && count == 1 &&
           codes_get_long(h, key, &value) == CODES_SUCCESS && value == expected;
}

static int scalar_long(codes_handle* h, const char* key, long* value)
{
    size_t count = 0;
    int err = 0;
    if (codes_get_size(h, key, &count) != CODES_SUCCESS || count != 1) return 0;
    if (codes_is_missing(h, key, &err) || err != CODES_SUCCESS) return 0;
    return codes_get_long(h, key, value) == CODES_SUCCESS;
}

static int scalar_double(codes_handle* h, const char* key, double* value)
{
    size_t count = 0;
    int err = 0;
    if (codes_get_size(h, key, &count) != CODES_SUCCESS || count != 1) return 0;
    if (codes_is_missing(h, key, &err)) {
        *value = NAN;
        return err == CODES_SUCCESS;
    }
    return err == CODES_SUCCESS &&
           codes_get_double(h, key, value) == CODES_SUCCESS && isfinite(*value);
}

static int inspect(const unsigned char* bytes, size_t size)
{
    if (size < 12 || size > MAX_MESSAGE_BYTES ||
        memcmp(bytes, "BUFR", 4) != 0 || bytes[7] != 4 ||
        (((size_t)bytes[4] << 16) | ((size_t)bytes[5] << 8) | bytes[6]) != size ||
        memcmp(bytes + size - 4, "7777", 4) != 0) return 0;

    codes_handle* h = codes_handle_new_from_message_copy(NULL, bytes, size);
    if (!h) return 0;
    int ok = 0;
    long descriptors[2] = {0, 0};
    size_t count = 0;
    if (!one_long(h, "edition", 4) ||
        !one_long(h, "masterTableNumber", 0) ||
        !one_long(h, "masterTablesVersionNumber", 28) ||
        !one_long(h, "localTablesVersionNumber", 0) ||
        !one_long(h, "dataCategory", 0) ||
        !one_long(h, "numberOfSubsets", 1) ||
        !(one_long(h, "compressedData", 0) || one_long(h, "compressedData", 1)) ||
        codes_get_size(h, "unexpandedDescriptors", &count) != CODES_SUCCESS || count != 2)
        goto done;
    if (codes_get_long_array(h, "unexpandedDescriptors", descriptors, &count) != CODES_SUCCESS ||
        count != 2 || descriptors[0] != 301150 || descriptors[1] != 307080)
        goto done;
    if (codes_set_long(h, "unpack", 1) != CODES_SUCCESS) goto done;

    const char* identity_keys[] = {
        "wigosIdentifierSeries", "wigosIssuerOfIdentifier", "wigosIssueNumber",
        "blockNumber", "stationNumber", "year", "month", "day", "hour", "minute"
    };
    long identity[10];
    for (size_t i = 0; i < 10; ++i)
        if (!scalar_long(h, identity_keys[i], &identity[i])) goto done;
    if (identity[0] != 0 || identity[1] != 20000 || identity[2] != 0 ||
        identity[3] < 0 || identity[3] > 99 || identity[4] < 0 || identity[4] > 999 ||
        identity[5] < 1900 || identity[5] > 9999 ||
        identity[6] < 1 || identity[6] > 12 || identity[7] < 1 || identity[7] > 31 ||
        identity[8] < 0 || identity[8] > 23 || identity[9] < 0 || identity[9] > 59)
        goto done;
    char wigos[32] = {0};
    char expected[6] = {0};
    size_t length = sizeof(wigos);
    if (codes_get_string(h, "wigosLocalIdentifierCharacter", wigos, &length) != CODES_SUCCESS)
        goto done;
    if (snprintf(expected, sizeof(expected), "%02ld%03ld", identity[3], identity[4]) != 5 ||
        memcmp(wigos, expected, 6) != 0)
        goto done;

    const char* keys[] = {
        "latitude", "longitude", "heightOfStationGroundAboveMeanSeaLevel",
        "airTemperature", "pressureReducedToMeanSeaLevel", "windSpeed", "windDirection"
    };
    double values[7];
    for (size_t i = 0; i < 7; ++i)
        if (!scalar_double(h, keys[i], &values[i])) goto done;
    if (!isfinite(values[0]) || values[0] < -90 || values[0] > 90 ||
        !isfinite(values[1]) || values[1] < -180 || values[1] > 180) goto done;

    printf("0-20000-0-%s\t%04ld-%02ld-%02ldT%02ld:%02ld:00Z",
           expected, identity[5], identity[6], identity[7], identity[8], identity[9]);
    for (size_t i = 0; i < 7; ++i) printf("\t%.17g", values[i]);
    putchar('\n');
    ok = 1;
done:
    codes_handle_delete(h);
    return ok;
}

int main(int argc, char** argv)
{
    if (argc != 3) return 2;
    codes_context_set_definitions_path(NULL, argv[1]);
    FILE* file = fopen(argv[2], "rb");
    if (!file) return 2;
    unsigned char bytes[MAX_MESSAGE_BYTES + 1U];
    size_t size = fread(bytes, 1, sizeof(bytes), file);
    int failed = ferror(file);
    fclose(file);
    if (failed || !inspect(bytes, size)) {
        fprintf(stderr, "Unsupported or invalid bounded SYNOP message\n");
        return 1;
    }
    return 0;
}
