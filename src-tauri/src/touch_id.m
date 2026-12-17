#import <LocalAuthentication/LocalAuthentication.h>
#import <dispatch/dispatch.h>

// Called only on a blocking worker. A null reason is an availability check.
int grimoire_touch_id(const char *reason) {
    @autoreleasepool {
        LAContext *context = [[LAContext alloc] init];
        LAPolicy policy = LAPolicyDeviceOwnerAuthenticationWithBiometrics;
        if (![context canEvaluatePolicy:policy error:NULL]) return 0;
        if (!reason) return 1;
        context.localizedFallbackTitle = @"";
        dispatch_semaphore_t done = dispatch_semaphore_create(0);
        __block BOOL verified = NO;
        [context evaluatePolicy:policy localizedReason:[NSString stringWithUTF8String:reason]
                          reply:^(BOOL success, NSError *error) {
            verified = success;
            dispatch_semaphore_signal(done);
        }];
        if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 60 * NSEC_PER_SEC))) {
            [context invalidate];
            return 0;
        }
        return verified;
    }
}
