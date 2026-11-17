"""R1 deterministic transport fixture; synthetic data only; no stored request logs."""
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    def log_message(self, *args): pass
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get('Content-Length', '0'))))
        if self.headers.get('Authorization') != 'Bearer synthetic-r1-key':
            self.send_error(401); return
        messages = body['messages']
        system, text = messages[0]['content'], messages[-1]['content']
        if '独立云端文本任务助手' in system:
            answer = '合成独立任务结果。'
        else:
            memory, todos = [], []
            if '记住' in text or '帮我记录我喜欢' in text:
                fact = '我爱吃抹茶蛋糕' if '我爱吃' in text else ('我喜欢吃抹茶蛋糕' if '我喜欢吃' in text else '喜欢抹茶蛋糕')
                memory = [{'path':'life/food.md','content':'# 口味\n' + fact}]
            elif '猜测' in text:
                memory = [{'path':'life/inference.md','content':'待确认推测：用户可能喜欢抹茶蛋糕。'}]
            if '上课' in text:
                todos = [{'title':'上课','due':'明天9点'}]
            reply = '小故事：蛋糕想减肥，结果把自己的名字改成了空气。'
            if todos: reply += '事项收到，你希望提前多久提醒？当前尚未设置系统通知。'
            answer = json.dumps({'reply':reply,'tasks':[],'memory':memory,'todos':todos},ensure_ascii=False)
        payload = json.dumps({'choices':[{'message':{'content':answer}}]},ensure_ascii=False).encode()
        self.send_response(200); self.send_header('Content-Type','application/json'); self.send_header('Content-Length',str(len(payload))); self.end_headers(); self.wfile.write(payload)

if __name__ == '__main__':
    print('R1 synthetic fixture listening on loopback 9916',flush=True)
    ThreadingHTTPServer(('127.0.0.1',9916),Handler).serve_forever()
