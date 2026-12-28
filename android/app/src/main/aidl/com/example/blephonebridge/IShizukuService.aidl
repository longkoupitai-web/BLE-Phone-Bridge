
package com.example.blephonebridge;

interface IShizukuService {
    String getIdentity();
    String controlHotspot(boolean enable);
    void destroy();
}
