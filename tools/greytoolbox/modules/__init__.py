"""灰产工具箱模块注册"""
MODULES = []
def register(name, title, desc, routes):
    MODULES.append({"name": name, "title": title, "desc": desc, "routes": routes})
