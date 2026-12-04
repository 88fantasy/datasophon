export const serviceStatePresentation = (code: number) => {
  switch (code) {
    case 1:
      return { status: 'default' as const, textKey: 'runtimeWaiting' as const };
    case 2:
      return { status: 'success' as const, textKey: 'runtimeHealthy' as const };
    case 3:
      return { status: 'warning' as const, textKey: 'runtimeWarning' as const };
    case 4:
      return { status: 'error' as const, textKey: 'runtimeFailed' as const };
    default:
      return { status: 'default' as const, textKey: 'runtimeUnknown' as const };
  }
};
