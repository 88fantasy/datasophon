export const serviceStatePresentation = (code: number) => {
  switch (code) {
    case 1:
      return { status: 'default' as const, text: '待安装' };
    case 2:
      return { status: 'success' as const, text: '运行正常' };
    case 3:
      return { status: 'warning' as const, text: '存在告警' };
    case 4:
      return { status: 'error' as const, text: '存在异常' };
    default:
      return { status: 'default' as const, text: '状态未知' };
  }
};
