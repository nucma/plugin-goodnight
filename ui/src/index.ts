import { definePlugin } from "@halo-dev/ui-shared";
import { markRaw } from "vue";
import GoodnightIcon from "./components/GoodnightIcon";

export default definePlugin({
  routes: [
    {
      parentName: "Root",
      route: {
        path: "/goodnight",
        name: "GoodnightSignups",
        component: () => import("./views/SignupList.vue"),
        meta: {
          permissions: ["plugin:goodnight:view"],
          title: "晚安计划",
          menu: {
            name: "晚安计划",
            group: "content",
            icon: markRaw(GoodnightIcon),
            priority: 33,
            mobile: true,
          },
        },
      },
    },
  ],
});
