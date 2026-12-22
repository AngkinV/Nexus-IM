#import <AppKit/AppKit.h>
#import <ScriptingBridge/ScriptingBridge.h>
#import <Security/Security.h>
#include <libproc.h>
#include <sys/proc.h>
#include <sys/stat.h>
#include <poll.h>
#include <unistd.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>

@interface NexusTerminalTab : SBObject
@property (readonly) NSString *tty;
@property BOOL selected;
@end
@interface NexusTerminalWindow : SBObject
@property NSInteger index;
@property BOOL miniaturized;
- (SBElementArray *)tabs;
@end
@interface NexusTerminalApplication : SBApplication
- (SBElementArray *)windows;
@end
@interface NexusEventErrors : NSObject <SBApplicationDelegate>
@property (strong) NSError *error;
@end
@implementation NexusEventErrors
- (id)eventDidFail:(const AppleEvent *)event withError:(NSError *)error {
    self.error = error;
    return nil;
}
@end

static void emit(NSDictionary *value) {
    NSData *bytes = [NSJSONSerialization dataWithJSONObject:value options:0 error:NULL];
    fwrite(bytes.bytes, 1, bytes.length, stdout);
    fputc('\n', stdout);
    fflush(stdout);
}

static NSDictionary *processMetadata(pid_t pid, BOOL includeTty) {
    struct proc_bsdinfo info = {0};
    char executable[PROC_PIDPATHINFO_MAXSIZE] = {0};
    if (proc_pidinfo(pid, PROC_PIDTBSDINFO, 0, &info, sizeof(info)) != sizeof(info) ||
        info.pbi_pid != pid || info.pbi_uid != getuid() || info.pbi_ruid != getuid() ||
        info.pbi_status == SZOMB || (info.pbi_flags & PROC_FLAG_INEXIT) ||
        info.pbi_start_tvsec == 0 || info.pbi_start_tvusec >= 1000000 ||
        proc_pidpath(pid, executable, sizeof(executable)) <= 0) return nil;
    NSString *name = [[NSString stringWithUTF8String:executable] lastPathComponent];
    struct proc_bsdinfo current = {0};
    if (proc_pidinfo(pid, PROC_PIDTBSDINFO, 0, &current, sizeof(current)) != sizeof(current) ||
        current.pbi_uid != info.pbi_uid || current.pbi_ruid != info.pbi_ruid || current.pbi_ppid != info.pbi_ppid ||
        current.pbi_start_tvsec != info.pbi_start_tvsec || current.pbi_start_tvusec != info.pbi_start_tvusec ||
        current.pbi_status == SZOMB || (current.pbi_flags & PROC_FLAG_INEXIT) ||
        (includeTty && (current.e_tdev != info.e_tdev || current.e_tpgid != info.e_tpgid || current.pbi_pgid != info.pbi_pgid))) return nil;
    NSMutableDictionary *row = [@{ @"pid": @(info.pbi_pid), @"parentPid": @(info.pbi_ppid),
        @"uid": @(info.pbi_uid), @"startEpochSeconds": @(info.pbi_start_tvsec),
        @"startNanos": @(info.pbi_start_tvusec * 1000), @"executable": name,
        @"executablePath": [NSString stringWithUTF8String:executable] } mutableCopy];
    if (!includeTty) return row;
    const char *tty = info.e_tdev != (uint32_t)-1 && (info.pbi_flags & PROC_FLAG_CONTROLT)
        ? devname((dev_t)info.e_tdev, S_IFCHR) : NULL;
    if (!tty) return row;
    NSString *ttyName = [NSString stringWithUTF8String:tty];
    if (![ttyName hasPrefix:@"ttys"] || ttyName.length < 5 ||
        [[ttyName substringFromIndex:4] rangeOfCharacterFromSet:[[NSCharacterSet decimalDigitCharacterSet] invertedSet]].location != NSNotFound ||
        info.pbi_pgid != info.e_tpgid) return row;
    row[@"tty"] = [@"/dev/" stringByAppendingString:ttyName];
    return row;
}

static NSString *codeDirectoryHash(NSString *executablePath) {
    SecStaticCodeRef code = NULL;
    if (SecStaticCodeCreateWithPath((__bridge CFURLRef)[NSURL fileURLWithPath:executablePath], kSecCSDefaultFlags, &code) != errSecSuccess) return nil;
    CFDictionaryRef information = NULL;
    OSStatus result = SecStaticCodeCheckValidity(code, kSecCSNoNetworkAccess, NULL);
    if (result == errSecSuccess) result = SecCodeCopySigningInformation(code, kSecCSDefaultFlags, &information);
    CFRelease(code);
    if (result != errSecSuccess) return nil;
    NSDictionary *values = CFBridgingRelease(information);
    NSData *digest = values[(__bridge NSString *)kSecCodeInfoUnique];
    if (![digest isKindOfClass:[NSData class]] || digest.length != 20) return nil;
    const unsigned char *bytes = digest.bytes;
    char hash[41] = {0};
    for (NSUInteger index = 0; index < digest.length; index++) snprintf(hash + index * 2, 3, "%02x", bytes[index]);
    return [NSString stringWithUTF8String:hash];
}

static BOOL loadedCodeMatches(pid_t pid, NSString *expectedHash) {
    SecCodeRef code = NULL;
    NSDictionary *attributes = @{ (__bridge NSString *)kSecGuestAttributePid: @(pid) };
    if (SecCodeCopyGuestWithAttributes(NULL, (__bridge CFDictionaryRef)attributes, kSecCSDefaultFlags, &code) != errSecSuccess) return NO;
    SecRequirementRef requirement = NULL;
    OSStatus result = SecRequirementCreateWithString((__bridge CFStringRef)[NSString stringWithFormat:@"cdhash H\"%@\"", expectedHash],
        kSecCSDefaultFlags, &requirement);
    // SigningInformation alone describes disk code. Require the kernel to match the loaded guest.
    if (result == errSecSuccess) result = SecCodeCheckValidity(code, kSecCSNoNetworkAccess | kSecCSMatchGuestRequirementInKernel, requirement);
    if (requirement) CFRelease(requirement);
    CFRelease(code);
    return result == errSecSuccess;
}

static NSRunningApplication *terminalAncestor(NSDictionary *row) {
    NSMutableSet *seen = [NSMutableSet set];
    for (NSUInteger depth = 0; depth < 32; depth++) {
        NSNumber *parentPid = row[@"parentPid"];
        if (parentPid.intValue <= 1 || [seen containsObject:parentPid]) return nil;
        [seen addObject:parentPid];
        row = processMetadata(parentPid.intValue, NO);
        if (!row) return nil;
        if ([@[@"tmux", @"screen"] containsObject:row[@"executable"]]) return nil;
        NSRunningApplication *application = [NSRunningApplication runningApplicationWithProcessIdentifier:parentPid.intValue];
        if (application) return [application.bundleIdentifier isEqualToString:@"com.apple.Terminal"] && !application.terminated ? application : nil;
    }
    return nil;
}

static BOOL sameProcess(NSDictionary *row, uint64_t seconds, uint64_t nanos, NSString *tty, NSString *executablePath) {
    return row && [row[@"startEpochSeconds"] unsignedLongLongValue] == seconds &&
        [row[@"startNanos"] unsignedLongLongValue] == nanos && [row[@"tty"] isEqualToString:tty] &&
        [row[@"executablePath"] isEqualToString:executablePath];
}

static NSString *selectUniqueTab(NexusTerminalApplication *application, NSString *tty,
                                NexusTerminalWindow **matchedWindow, NexusTerminalTab **matchedTab) {
    NSUInteger matches = 0, tabs = 0;
    SBElementArray *windows = application.windows;
    if (windows.count > 64) return @"LOCAL_SESSION_TERMINAL_TAB_AMBIGUOUS";
    for (NexusTerminalWindow *window in windows) {
        for (NexusTerminalTab *tab in window.tabs) {
            if (++tabs > 256) return @"LOCAL_SESSION_TERMINAL_TAB_AMBIGUOUS";
            if (![tab.tty isEqualToString:tty]) continue;
            matches++;
            *matchedWindow = window;
            *matchedTab = tab;
        }
    }
    if (matches == 0) return @"LOCAL_SESSION_TERMINAL_TAB_NOT_FOUND";
    if (matches != 1) return @"LOCAL_SESSION_TERMINAL_TAB_AMBIGUOUS";
    return nil;
}

static NSString *focus(pid_t pid, NSString *kind, uint64_t seconds, uint64_t nanos, NSString *tty, NSString *executablePath, NSString *expectedCodeHash) {
    NSDictionary *row = processMetadata(pid, YES);
    if (!sameProcess(row, seconds, nanos, tty, executablePath)) return @"LOCAL_SESSION_PROCESS_UNVERIFIED";
    NSArray *executables = [kind isEqualToString:@"pi-cli"] ? @[@"node", @"nodejs"] :
        [kind isEqualToString:@"claude-code"] ? @[@"claude"] : [kind isEqualToString:@"codex"] ? @[@"codex"] : @[];
    if (![executables containsObject:row[@"executable"]]) return @"LOCAL_SESSION_PRODUCT_UNSUPPORTED";
    if ([kind isEqualToString:@"codex"] && !loadedCodeMatches(pid, expectedCodeHash)) return @"LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED";
    NSRunningApplication *terminal = terminalAncestor(row);
    if (!terminal) return @"LOCAL_SESSION_TERMINAL_UNSUPPORTED";
    NSDictionary *terminalIdentity = processMetadata(terminal.processIdentifier, NO);
    NexusTerminalApplication *application = (NexusTerminalApplication *)[SBApplication applicationWithProcessIdentifier:terminal.processIdentifier];
    NexusEventErrors *errors = [NexusEventErrors new];
    application.delegate = errors;
    NexusTerminalWindow *window = nil;
    NexusTerminalTab *tab = nil;
    NSString *failure = selectUniqueTab(application, tty, &window, &tab);
    if (errors.error) return errors.error.code == -1743 ? @"LOCAL_SESSION_TERMINAL_AUTOMATION_DENIED" : @"LOCAL_SESSION_TERMINAL_OPEN_FAILED";
    if (failure) return failure;
    emit(@{ @"status": @"focus_ready" });
    struct pollfd input = { STDIN_FILENO, POLLIN, 0 };
    char confirmation[16] = {0};
    if (poll(&input, 1, 10000) <= 0 || !fgets(confirmation, sizeof(confirmation), stdin) || strcmp(confirmation, "focus\n") != 0) {
        return @"LOCAL_BRIDGE_CALLER_CHANGED";
    }
    if (!sameProcess(processMetadata(pid, YES), seconds, nanos, tty, executablePath) || terminal.terminated ||
        ![terminalIdentity isEqualToDictionary:processMetadata(terminal.processIdentifier, NO)]) return @"LOCAL_SESSION_PROCESS_UNVERIFIED";
    failure = selectUniqueTab(application, tty, &window, &tab);
    if (failure) return failure;
    if (errors.error) return errors.error.code == -1743 ? @"LOCAL_SESSION_TERMINAL_AUTOMATION_DENIED" : @"LOCAL_SESSION_TERMINAL_OPEN_FAILED";
    if (!sameProcess(processMetadata(pid, YES), seconds, nanos, tty, executablePath) || terminal.terminated ||
        ![terminalIdentity isEqualToDictionary:processMetadata(terminal.processIdentifier, NO)]) return @"LOCAL_SESSION_PROCESS_UNVERIFIED";
    NSRunningApplication *currentTerminal = terminalAncestor(processMetadata(pid, YES));
    if (!currentTerminal || currentTerminal.processIdentifier != terminal.processIdentifier) return @"LOCAL_SESSION_TERMINAL_UNSUPPORTED";
    if ([kind isEqualToString:@"codex"] && !loadedCodeMatches(pid, expectedCodeHash)) return @"LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED";
    if (!sameProcess(processMetadata(pid, YES), seconds, nanos, tty, executablePath)) return @"LOCAL_SESSION_PROCESS_UNVERIFIED";
    tab.selected = YES;
    if (errors.error) return @"LOCAL_SESSION_FOCUS_RESULT_UNKNOWN";
    window.miniaturized = NO;
    if (errors.error) return @"LOCAL_SESSION_FOCUS_RESULT_UNKNOWN";
    window.index = 1;
    if (errors.error || terminal.terminated || ![terminal activateWithOptions:NSApplicationActivateIgnoringOtherApps]) return @"LOCAL_SESSION_FOCUS_RESULT_UNKNOWN";
    NSDate *activationDeadline = [NSDate dateWithTimeIntervalSinceNow:0.5];
    while (!terminal.active && !terminal.terminated && activationDeadline.timeIntervalSinceNow > 0) {
        [[NSRunLoop currentRunLoop] runMode:NSDefaultRunLoopMode beforeDate:[NSDate dateWithTimeIntervalSinceNow:0.05]];
    }
    if (!tab.selected || window.miniaturized || window.index != 1 || !terminal.active || errors.error ||
        !sameProcess(processMetadata(pid, YES), seconds, nanos, tty, executablePath) ||
        ([kind isEqualToString:@"codex"] && !loadedCodeMatches(pid, expectedCodeHash))) return @"LOCAL_SESSION_FOCUS_RESULT_UNKNOWN";
    return nil;
}

int main(int argc, const char *argv[]) {
    @autoreleasepool {
        @try {
            if (argc == 3 && strcmp(argv[1], "code-identity") == 0) {
                NSString *path = [NSString stringWithUTF8String:argv[2]];
                NSString *hash = path.isAbsolutePath ? codeDirectoryHash(path) : nil;
                emit(hash ? @{ @"codeDirectoryHash": hash } : @{ @"status": @"LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED" });
                return 0;
            }
            if (argc != 3 && argc != 7 && argc != 9) { emit(@{ @"status": @"LOCAL_SESSION_IDENTITY_INVALID" }); return 0; }
            const char *pidText = argc == 9 ? argv[3] : argv[2];
            char *end;
            long pid = strtol(pidText, &end, 10);
            if (*end || pid <= 1 || pid > INT_MAX) { emit(@{ @"status": @"LOCAL_SESSION_IDENTITY_INVALID" }); return 0; }
            if (argc == 3) {
                if (strcmp(argv[1], "metadata") && strcmp(argv[1], "terminal")) { emit(@{ @"status": @"LOCAL_SESSION_IDENTITY_INVALID" }); return 0; }
                NSDictionary *row = processMetadata((pid_t)pid, strcmp(argv[1], "terminal") == 0);
                if (!row) { emit(@{ @"status": @"LOCAL_SESSION_PROCESS_UNVERIFIED" }); return 0; }
                emit(row);
                return 0;
            }
            uint64_t seconds = strtoull(argc == 9 ? argv[4] : argv[3], &end, 10);
            if (*end || seconds == 0) { emit(@{ @"status": @"LOCAL_SESSION_IDENTITY_INVALID" }); return 0; }
            uint64_t nanos = strtoull(argc == 9 ? argv[5] : argv[4], &end, 10);
            if (*end || nanos >= 1000000000 || (argc == 9 ? strcmp(argv[1], "focus") : strcmp(argv[1], "verify-code"))) {
                emit(@{ @"status": @"LOCAL_SESSION_IDENTITY_INVALID" }); return 0;
            }
            NSString *hash = [NSString stringWithUTF8String:argc == 9 ? argv[8] : argv[6]];
            if ((argc == 7 || strcmp(argv[2], "codex") == 0) && (hash.length != 40 ||
                [hash rangeOfCharacterFromSet:[[NSCharacterSet characterSetWithCharactersInString:@"0123456789abcdef"] invertedSet]].location != NSNotFound)) {
                emit(@{ @"status": @"LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED" }); return 0;
            }
            if (argc == 7) {
                NSString *path = [NSString stringWithUTF8String:argv[5]];
                NSDictionary *before = processMetadata((pid_t)pid, NO);
                if (!before || [before[@"startEpochSeconds"] unsignedLongLongValue] != seconds ||
                    [before[@"startNanos"] unsignedLongLongValue] != nanos || ![before[@"executablePath"] isEqualToString:path]) {
                    emit(@{ @"status": @"LOCAL_SESSION_PROCESS_UNVERIFIED" }); return 0;
                }
                BOOL verified = loadedCodeMatches((pid_t)pid, hash);
                if (![before isEqualToDictionary:processMetadata((pid_t)pid, NO)]) {
                    emit(@{ @"status": @"LOCAL_SESSION_PROCESS_UNVERIFIED" }); return 0;
                }
                emit(@{ @"status": verified ? @"verified_loaded_code" : @"LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED" });
                return 0;
            }
            NSString *failure = focus((pid_t)pid, [NSString stringWithUTF8String:argv[2]], seconds, nanos,
                [NSString stringWithUTF8String:argv[6]], [NSString stringWithUTF8String:argv[7]], hash);
            emit(@{ @"status": failure ?: @"focused_existing_terminal" });
        } @catch (NSException *exception) {
            emit(@{ @"status": @"LOCAL_SESSION_FOCUS_RESULT_UNKNOWN" });
        }
    }
    return 0;
}
