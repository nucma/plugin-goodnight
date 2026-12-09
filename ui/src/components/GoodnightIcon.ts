import { defineComponent, h } from "vue";

// 月亮 + 星芒：晚安入口与投稿信封图标区分，保持控制台线性图标风格。
export default defineComponent({
  name: "GoodnightIcon",
  render() {
    return h(
      "svg",
      {
        xmlns: "http://www.w3.org/2000/svg",
        viewBox: "0 0 24 24",
        width: "1.2em",
        height: "1.2em",
        "aria-hidden": "true",
      },
      [
        h("path", {
          fill: "currentColor",
          d: "M12.3 3a9 9 0 1 0 8.67 11.28A7.5 7.5 0 0 1 12.3 3zm6.2-.3l.86 2.34 2.34.86-2.34.86L18.5 9.1l-.86-2.34-2.34-.86 2.34-.86L18.5 2.7zM5.2 3.7l.55 1.5 1.5.55-1.5.55L5.2 7.8l-.55-1.5-1.5-.55 1.5-.55L5.2 3.7z",
        }),
      ]
    );
  },
});
