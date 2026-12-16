"""Exercise the request handler without binding sockets or loading a model."""
import io
import json
import unittest
from unittest.mock import Mock
import numpy as np

from alignment_server import handler_for


class AlignmentServerTests(unittest.TestCase):
    def request(self, worker, data, authorization='Bearer secret', size=None, path='/align'):
        handler = object.__new__(handler_for(worker, 'secret'))
        body = json.dumps(data).encode()
        handler.path = path
        handler.headers = {'Authorization': authorization,
                           'Content-Length': str(len(body) if size is None else size)}
        handler.rfile = io.BytesIO(body)
        handler.reply = Mock()
        handler.do_POST()
        return handler.reply.call_args.args

    def data(self):
        return {'source': [{'id': 1, 'text': 'Hello'}],
                'target': [{'id': 2, 'text': 'Γεια'}], 'sourceLang': 'en', 'targetLang': 'el'}

    def test_authentication_and_size_checked_before_inference(self):
        worker = Mock()
        self.assertEqual(self.request(worker, self.data(), authorization='')[0], 401)
        self.assertEqual(self.request(worker, self.data(), size=500001)[0], 413)
        worker.align.assert_not_called()

    def test_rejects_malformed_sentence(self):
        worker = Mock()
        data = self.data()
        data['source'][0]['id'] = True
        self.assertEqual(self.request(worker, data)[0], 400)
        worker.align.assert_not_called()

    def test_valid_request_and_model_failure(self):
        worker = Mock()
        worker.align.return_value = {'groups': []}
        self.assertEqual(self.request(worker, self.data()), (200, {'groups': []}))
        worker.align.assert_called_once_with(self.data()['source'], self.data()['target'], 'en', 'el')
        worker.align.side_effect = ValueError('Passage too large')
        self.assertEqual(self.request(worker, self.data())[0], 422)
        worker.align.side_effect = RuntimeError('private internal detail')
        self.assertEqual(self.request(worker, self.data()), (500, {'error': 'Local alignment failed'}))

    def test_book_and_embedding_routes_use_their_own_worker_operations(self):
        worker = Mock()
        worker.align_book.return_value = {'version':'semantic-book-v1','groups':[]}
        self.assertEqual(self.request(worker,self.data(),path='/align-book')[0],200)
        worker.align_book.assert_called_once()
        worker.align.assert_not_called()
        worker.normalization = 'none'
        worker.encode.return_value = {'Hello':np.array([.5,.5])}
        status, body = self.request(worker,{'source':self.data()['source'],'sourceLang':'en'},path='/embed')
        self.assertEqual(status,200)
        self.assertEqual(body['vectors'],[[.5,.5]])
        self.assertEqual(body['model'],'mlMiniLM-none-windows-v1')
